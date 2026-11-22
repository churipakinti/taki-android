/*
 * DownloadService.kt
 * Copyright (C) 2009-2023 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.MutableLiveData
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.java.KoinJavaComponent.inject
import org.moire.ultrasonic.R
import org.moire.ultrasonic.app.UApp
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.service.DownloadState.Companion.isFinalState
import org.moire.ultrasonic.util.CacheCleaner
import org.moire.ultrasonic.util.ExistingFileIndex
import org.moire.ultrasonic.util.FileUtil
import org.moire.ultrasonic.util.FileUtil.getCompleteFile
import org.moire.ultrasonic.util.FileUtil.getPartialFile
import org.moire.ultrasonic.util.FileUtil.getPinnedFile
import org.moire.ultrasonic.util.JavaFile
import org.moire.ultrasonic.util.Settings
import org.moire.ultrasonic.util.Storage
import org.moire.ultrasonic.util.Util
import org.moire.ultrasonic.util.Util.stopForegroundRemoveNotification
import timber.log.Timber

private const val NOTIFICATION_CHANNEL_ID = "org.moire.ultrasonic"
private const val NOTIFICATION_CHANNEL_NAME = "Ultrasonic background service"
private const val NOTIFICATION_ID = 3033

private const val CHECK_INTERVAL = 5000L

/**
 * Android Foreground service which is used to download tracks even when the app is not visible
 *
 * "A foreground service is a service that the user is
 * actively aware of and isn’t a candidate for the system to kill when low on memory."
 *
 */
class DownloadService :
    Service(),
    KoinComponent {
    private var scope: CoroutineScope? = null
    private val storageMonitor: ExternalStorageMonitor by inject()
    private val cacheCleaner: CacheCleaner by inject()
    private val binder: IBinder = SimpleServiceBinder(this)

    private var isInForeground = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var isShuttingDown = false
    private var retrying = false

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()

        // Create Coroutine lifecycle scope. We use a SupervisorJob(), otherwise the failure of one
        // would mean the failure of all jobs!
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        val notificationManagerCompat = NotificationManagerCompat.from(this)

        // Create Notification Channel
        Util.ensureNotificationChannel(
            id = NOTIFICATION_CHANNEL_ID,
            name = NOTIFICATION_CHANNEL_NAME,
            importance = 2,
            notificationManager = notificationManagerCompat
        )
        updateNotification()

        if (wifiLock == null) {
            wifiLock = Util.createWifiLock(toString())
            wifiLock?.acquire()
        }

        startFuture?.set(this)
        Timber.i("DownloadService created")
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        startFuture = null

        isShuttingDown = true
        isInForeground = false
        stopForegroundRemoveNotification()

        wifiLock?.release()
        wifiLock = null

        clearDownloads()
        observableDownloads.value = listOf()

        scope?.cancel()
        scope = null

        Timber.i("DownloadService destroyed")
    }

    @Synchronized
    fun processNextTracks() {
        retrying = false
        if (
            !Util.hasUsableNetwork() ||
            !Util.isExternalStoragePresent() ||
            !storageMonitor.isExternalStorageAvailable
        ) {
            retryProcessNextTracks()
            return
        }

        Timber.v("DownloadService processNextTracks checking downloads")
        var listChanged = false

        // Fill up active List with waiting tasks
        while (activeDownloads.size < Settings.PARALLEL_DOWNLOADS && downloadQueue.peek() != null) {
            // Use poll() instead of remove() which throws an Exception if there is no element.
            val track: DownloadableTrack = downloadQueue.poll() ?: continue

            val downloadTask = DownloadTask(track, scope!!, ::downloadStateChangedCallback)
            activeDownloads[track.id] = downloadTask

            downloadTask.start()
            listChanged = true
        }

        // Stop Executor service when done downloading
        if (activeDownloads.isEmpty()) {
            cacheCleaner.cleanSpace()
            stopSelf()
        }

        if (listChanged) {
            updateLiveData()
        }
    }

    private fun retryProcessNextTracks() {
        Timber.i("Scheduling retry to process next tracks")
        if (isShuttingDown || retrying) return
        retrying = true
        Handler(Looper.getMainLooper()).postDelayed(
            { if (retrying) processNextTracks() },
            CHECK_INTERVAL
        )
    }

    private fun downloadStateChangedCallback(
        item: DownloadableTrack,
        downloadState: DownloadState,
        progress: Int?
    ) {
        postState(item.track, downloadState, progress)

        // Must run before the isFinalState() check below: RETRYING is itself a final state for
        // the just-finished DownloadTask, and processNextTracks() stops the service once
        // activeDownloads and downloadQueue are both empty. Re-queueing the item first ensures
        // that check sees it, instead of stopping the service with the retry stranded in
        // downloadQueue with nothing left to ever process it.
        when (downloadState) {
            DownloadState.FAILED -> {
                downloadQueue.remove(item)
                failedList[item.id] = item
            }

            DownloadState.RETRYING -> {
                item.tryCount++
                downloadQueue.add(item)
            }

            else -> {}
        }

        if (downloadState.isFinalState()) {
            activeDownloads.remove(item.id)
            processNextTracks()
        }
    }

    // We should use a single notification builder, otherwise the notification may not be updated
    // Set some values that never change
    private val notificationBuilder: NotificationCompat.Builder by lazy {
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ultrasonic)
            .setAutoCancel(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(Util.getPendingIntentToShowPlayer(this))
            .setPriority(NotificationCompat.PRIORITY_LOW)
    }

    private fun updateNotification() {
        val notification = buildForegroundNotification()

        if (isInForeground) {
            val manager = NotificationManagerCompat.from(this)
            Util.postNotificationIfPermitted(manager, NOTIFICATION_ID, notification)
            Timber.v("Updated notification")
        } else {
            startForeground(NOTIFICATION_ID, notification)
            isInForeground = true
            Timber.v("Created Foreground notification")
        }
    }

    /**
     * This method builds a notification, reusing the Notification Builder if possible
     */
    @Suppress("SpreadOperator")
    private fun buildForegroundNotification(): Notification {
        notificationBuilder.setContentTitle(getString(R.string.notification_downloading_title))
        return notificationBuilder.build()
    }

    @Suppress("MagicNumber", "NestedBlockDepth", "TooManyFunctions")
    companion object {

        private var startFuture: SettableFuture<DownloadService>? = null

        private val downloadQueue = PriorityBlockingQueue<DownloadableTrack>()
        private val activeDownloads = ConcurrentHashMap<String, DownloadTask>()
        private val failedList = ConcurrentHashMap<String, DownloadableTrack>()

        // The generic list models expect a LiveData, so even though we are using Rx for many events
        // surrounding playback the list of Downloads is published as LiveData.
        val observableDownloads = MutableLiveData<List<Track>>()

        private var backgroundPriorityCounter = 100

        // download() is only @Synchronized around firing off the launch{} below, not around the
        // actual check-then-add sequence in downloadAsync() - two overlapping calls (double-tap
        // download, or triggered from two screens) could both pass the "not already queued/
        // active" check before either inserted, queuing the same track twice and racing two
        // DownloadTasks writing the same file. This mutex serializes that whole sequence instead.
        private val downloadQueueMutex = Mutex()

        @Synchronized
        fun download(
            tracks: List<Track>,
            save: Boolean = false,
            isHighPriority: Boolean = false,
            updateSaveFlag: Boolean = false
        ) {
            CoroutineScope(Dispatchers.IO).launch {
                downloadAsync(tracks, save, isHighPriority, updateSaveFlag)
            }
        }

        suspend fun downloadAsync(
            tracks: List<Track>,
            save: Boolean = false,
            isHighPriority: Boolean = false,
            updateSaveFlag: Boolean = false
        ) {
            withContext(Dispatchers.IO) {
                downloadQueueMutex.withLock {
                    // Remove tracks which are already downloaded and update the save flag
                    // if needed
                    var filteredTracks = if (updateSaveFlag) {
                        setSaveFlagForTracks(save, tracks)
                    } else {
                        removeDownloadedTracksFromList(tracks)
                    }

                    // Remove tracks which are currently downloading
                    filteredTracks = filteredTracks.filter {
                        !downloadQueue.any { i -> i.id == it.id } &&
                            !activeDownloads.containsKey(it.id)
                    }

                    // The remaining tracks should be added to the download queue
                    // By using the counter we ensure that the songs are added in the correct order
                    var priority = 0
                    val tracksToDownload =
                        filteredTracks.map {
                            DownloadableTrack(
                                it,
                                save,
                                0,
                                if (isHighPriority) priority++ else backgroundPriorityCounter++
                            )
                        }

                    if (tracksToDownload.isNotEmpty()) {
                        downloadQueue.addAll(tracksToDownload)
                        tracksToDownload.forEach {
                            // A manual retry re-queues a track that may still have a stale
                            // FAILED entry from a previous attempt. getDownloadState() checks
                            // failedList before checking whether the file now exists, so leaving
                            // it here would keep showing FAILED even after this retry succeeds.
                            failedList.remove(it.id)
                            postState(it.track, DownloadState.QUEUED)
                        }
                        processNextTracksOnService()
                    }
                }
            }
        }

        private fun removeDownloadedTracksFromList(tracks: List<Track>): List<Track> {
            // Storage.getFromPath() never returns null for the default (non-SAF) storage
            // backend -- JavaFile.getFromPath() unconditionally wraps File(path) regardless of
            // whether it exists, unlike Storage.isPathExists() which correctly checks
            // File.exists(). Using getFromPath()'s nullability as an existence check here meant
            // every track passed to this function (e.g. PlaybackService's next-track pre-cache)
            // was treated as already downloaded and skipped, posting a false DONE/PINNED state
            // before any real download was ever attempted. Confirmed on-device: Offline mode
            // showed "No media found" while affected tracks still showed the downloaded
            // checkmark.
            return tracks.filter { track ->
                if (FileUtil.resolveExistingFile(track.getCompleteFile()) != null) {
                    postState(track, DownloadState.DONE)
                    return@filter false
                }
                if (FileUtil.resolveExistingFile(track.getPinnedFile()) != null) {
                    postState(track, DownloadState.PINNED)
                    return@filter false
                }
                true
            }
        }

        private fun updateLiveData() {
            val temp: MutableList<Track> = ArrayList()
            temp.addAll(activeDownloads.values.map { it.downloadTrack.track })
            temp.addAll(downloadQueue.map { x -> x.track })
            observableDownloads.postValue(temp.distinct().sorted())
        }

        fun clearDownloads() {
            // Clear the pending queue
            while (!downloadQueue.isEmpty()) {
                postState(downloadQueue.remove().track, DownloadState.IDLE)
            }
            // Cancel all active downloads
            for (download in activeDownloads) {
                download.value.cancel()
            }
            activeDownloads.clear()
            updateLiveData()
        }

        private fun setSaveFlagForTracks(shouldPin: Boolean, tracks: List<Track>): List<Track> {
            // Walk through the tracks. If a track is pinned or complete and needs to be changed
            // to the other state, rename it, but don't return it, thereby excluding it from
            // further processing.
            // If it is neither pinned nor saved, return it, so that it can be processed.
            //
            // Same Storage.getFromPath()-as-an-existence-check bug as
            // removeDownloadedTracksFromList above: it never returns null for the default
            // storage backend, so every track looked already complete/pinned. Since the real
            // "Download" button always calls into this function (DownloadUtil.justDownload
            // passes updateSaveFlag = true), this fired on every single download attempt,
            // immediately posting a false PINNED/DONE state and attempting a doomed rename of a
            // nonexistent file (silently swallowed by renameOrDeleteIfAlreadyExists's
            // catch-all) before the track was ever actually queued.
            val filteredTracks: List<Track> = tracks.map { track ->
                if (shouldPin) {
                    FileUtil.resolveExistingFile(track.getCompleteFile())?.let { existing ->
                        val completeFile = Storage.getFromPath(existing)!!
                        Storage.renameOrDeleteIfAlreadyExists(
                            completeFile,
                            FileUtil.withExtension(track.getPinnedFile(), FileUtil.getExtension(existing))
                        )
                        postState(track, DownloadState.PINNED)
                    }
                } else {
                    FileUtil.resolveExistingFile(track.getPinnedFile())?.let { existing ->
                        val pinnedFile = Storage.getFromPath(existing)!!
                        Storage.renameOrDeleteIfAlreadyExists(
                            pinnedFile,
                            FileUtil.withExtension(track.getCompleteFile(), FileUtil.getExtension(existing))
                        )
                        postState(track, DownloadState.DONE)
                    }
                }
                track
            }

            // Update Pinned flag of items in progress
            downloadQueue.filter { item -> tracks.any { it.id == item.id } }
                .forEach { it.pinned = shouldPin }
            tracks.forEach {
                activeDownloads[it.id]?.downloadTrack?.pinned = shouldPin
            }
            tracks.forEach {
                failedList[it.id]?.pinned = shouldPin
            }
            return filteredTracks
        }

        fun requestStop() {
            val context = UApp.applicationContext()
            val intent = Intent(context, DownloadService::class.java)
            context.stopService(intent)
            failedList.clear()
        }

        private fun delete(track: Track) {
            CoroutineScope(Dispatchers.IO).launch {
                deleteAsync(track)
            }
        }

        private suspend fun deleteAsync(track: Track) {
            withContext(Dispatchers.IO) {
                downloadQueue.get(track.id)?.let { downloadQueue.remove(it) }
                failedList[track.id]?.let { downloadQueue.remove(it) }
                cancelDownload(track)

                Storage.delete(track.getPartialFile())
                Storage.delete(track.getPartialFile() + ".resume")
                FileUtil.fileVariants(track.getCompleteFile()).forEach { Storage.delete(it) }
                FileUtil.fileVariants(track.getPinnedFile()).forEach { Storage.delete(it) }

                // If a persisted media file could not actually be removed from disk, we must not
                // then wipe its offline/database record: "row gone, file still present" is
                // exactly the orphaned-download inconsistency this path exists to avoid. A file
                // that is already absent counts as removed, so an already-missing download is
                // still cleaned up idempotently. A leftover .partial is transient cache scratch
                // (swept separately by CacheCleaner), not persisted media, so it does not block
                // cleanup here.
                if (FileUtil.resolveExistingFile(track.getCompleteFile()) != null ||
                    FileUtil.resolveExistingFile(track.getPinnedFile()) != null
                ) {
                    Timber.w(
                        "Could not delete downloaded media for %s; keeping its offline state",
                        track.id
                    )
                    postState(track, getDownloadState(track))
                    return@withContext
                }

                postState(track, DownloadState.IDLE)
                val cacheCleaner: CacheCleaner by inject(CacheCleaner::class.java)
                cacheCleaner.cleanDatabaseSelective(track)
                Util.scanMedia(track.getPinnedFile())
            }
        }

        @Synchronized
        fun delete(tracks: List<Track>) {
            tracks.forEach(::delete)
        }

        suspend fun deleteAsync(tracks: List<Track>) {
            tracks.forEach { deleteAsync(it) }
        }

        /**
         * The state of [track] as far as this process knows without looking at the disk, or null when
         * it is neither queued, downloading, retrying nor failed.
         */
        @Suppress("ReturnCount")
        private fun inFlightState(track: Track): DownloadState? {
            if (activeDownloads.contains(track.id)) return DownloadState.QUEUED
            if (downloadQueue.contains(track.id)) return DownloadState.QUEUED

            val downloadableTrack = activeDownloads[track.id]?.downloadTrack
            if (downloadableTrack != null) {
                if (downloadableTrack.tryCount > 0) return DownloadState.RETRYING
                return DownloadState.DOWNLOADING
            }
            if (failedList[track.id] != null) return DownloadState.FAILED
            return null
        }

        @Suppress("ReturnCount")
        fun getDownloadState(track: Track): DownloadState {
            inFlightState(track)?.let { return it }
            if (FileUtil.resolveExistingFile(track.getCompleteFile()) != null) return DownloadState.DONE
            if (FileUtil.resolveExistingFile(track.getPinnedFile()) != null) return DownloadState.PINNED
            return DownloadState.IDLE
        }

        /**
         * For each of [tracks], whether it is a finished download, that is whether
         * [getDownloadState] would answer [DownloadState.DONE] or [DownloadState.PINNED].
         *
         * Same answers as calling [getDownloadState] on every track, for the cost of listing each
         * directory once instead of asking the filesystem about every candidate file (a missing track
         * has about ten candidates, see [FileUtil.fileVariants]) and of building each track's path
         * once. Used where a whole queue is classified on the main thread (a server switch).
         *
         * Only the plain java.io.File storage is listed. The Storage Access Framework backend already
         * lists each parent directory once and remembers the result, so it is asked track by track.
         */
        fun areDownloaded(tracks: List<Track>): List<Boolean> {
            if (Storage.mediaRoot.value !is JavaFile) {
                return tracks.map { isFinishedDownload(getDownloadState(it)) }
            }
            val index = ExistingFileIndex()
            return tracks.map { track ->
                val inFlight = inFlightState(track)
                when {
                    inFlight != null -> isFinishedDownload(inFlight)
                    else -> isFinishedOnDisk(track, index)
                }
            }
        }

        private fun isFinishedDownload(state: DownloadState) =
            state == DownloadState.DONE || state == DownloadState.PINNED

        /**
         * The disk part of [getDownloadState]: a file with the complete name or the pinned name,
         * under any of the extensions of [FileUtil.fileVariants].
         */
        private fun isFinishedOnDisk(track: Track, index: ExistingFileIndex): Boolean {
            val pinned = track.getPinnedFile()
            val dir = FileUtil.getParentPath(pinned)
            val name = FileUtil.getNameFromPath(pinned)
            // The variants of a path are those of its file name only when the name carries the
            // extension; the names built by getSongFile always do. Anything else is asked as before.
            if (dir == null || !name.contains('.')) {
                return FileUtil.resolveExistingFile(track.getCompleteFile()) != null ||
                    FileUtil.resolveExistingFile(pinned) != null
            }
            return index.anyExists(dir, FileUtil.downloadFileNames(name))
        }

        private fun processNextTracksOnService() {
            val serviceFuture = startFuture ?: requestStart()
            serviceFuture.addListener({
                val service = serviceFuture.get()
                service.processNextTracks()
                Timber.i("DownloadService processNextTracks executed.")
            }, MoreExecutors.directExecutor())
        }

        private fun cancelDownload(track: Track) {
            activeDownloads[track.id]?.cancel()
        }

        private fun postState(track: Track, state: DownloadState, progress: Int? = null) {
            RxBus.trackDownloadStatePublisher.onNext(
                RxBus.TrackDownloadState(
                    track.id,
                    state,
                    progress
                )
            )
        }

        private fun requestStart(): ListenableFuture<DownloadService> {
            val future = SettableFuture.create<DownloadService>()
            startFuture = future
            startService()
            return future
        }

        private fun startService() {
            try {
                val context = UApp.applicationContext()
                val intent = Intent(context, DownloadService::class.java)
                context.startForegroundService(intent)
            } catch (e: IllegalStateException) {
                Timber.w(e, "Failed to start download service: the app is in the background")
            }
        }

        fun PriorityBlockingQueue<DownloadableTrack>.get(id: String): DownloadableTrack? {
            for (el in this) {
                if (el.id == id) return el
            }
            return null
        }

        fun PriorityBlockingQueue<DownloadableTrack>.contains(id: String): Boolean =
            (this.get(id) != null)
    }
}

class SimpleServiceBinder<S>(val service: S) : Binder()
