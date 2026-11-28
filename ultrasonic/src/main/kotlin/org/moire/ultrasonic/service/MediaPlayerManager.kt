/*
 * MediaPlayerController.kt
 * Copyright (C) 2009-2022 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */
package org.moire.ultrasonic.service

import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import androidx.annotation.IntRange
import androidx.fragment.app.Fragment
import androidx.media3.common.C
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
import androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
import androidx.media3.common.Player.REPEAT_MODE_OFF
import androidx.media3.common.Rating
import androidx.media3.common.StarRating
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import io.reactivex.rxjava3.disposables.CompositeDisposable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.KoinComponent
import org.moire.ultrasonic.R
import org.moire.ultrasonic.app.UApp
import org.moire.ultrasonic.data.ActiveServerProvider.Companion.OFFLINE_DB_ID
import org.moire.ultrasonic.data.RatingUpdate
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.service.MusicServiceFactory.getMusicService
import org.moire.ultrasonic.util.DownloadUtil
import org.moire.ultrasonic.util.ErrorMessageChannel
import org.moire.ultrasonic.util.PerfMetrics
import org.moire.ultrasonic.util.Settings
import org.moire.ultrasonic.util.Util
import org.moire.ultrasonic.util.Util.toast
import org.moire.ultrasonic.util.getTrackId
import org.moire.ultrasonic.util.launchWithToast
import org.moire.ultrasonic.util.setRating
import org.moire.ultrasonic.util.setStarred
import org.moire.ultrasonic.util.toMediaItems
import org.moire.ultrasonic.util.toTrack
import timber.log.Timber

private const val CONTROLLER_SWITCH_DELAY = 500L
private const val VOLUME_DELTA = 0.05f
private const val PLAYBACK_CHECKPOINT_INTERVAL = 5_000L

// After a playback error tears the PlaybackService/session down, the Media3 MediaController can
// be left permanently disconnected - every later transport call is silently dropped with
// "The controller is not connected. Ignoring ...". We detect that and rebuild the controller.
// How long a suspend caller (queue update) waits for the rebuilt controller to reconnect before
// giving up on this attempt.
private const val CONTROLLER_REBUILD_TIMEOUT_MS = 5_000L

// Minimum gap between rebuild attempts, so a session that dies immediately on every connect
// can't spin us into a tight rebuild/battery-drain loop.
private const val CONTROLLER_REBUILD_MIN_INTERVAL_MS = 2_000L

// Every timeline change makes Media3's MediaSessionLegacyStub publish the *entire* queue to the
// platform session (MediaSessionCompat.setQueue(), for Android Auto/Bluetooth/Wear legacy
// clients). The cost of one publication grows with the queue, so what stalls the main thread is
// the *number of mutations*: measured on a Pixel 7, removing 499 of 500 tracks one by one blocked
// it for 7.8 s, the same result as two range removals for 17 ms, and building 5,000 tracks in
// chunks of 200 took 20 s against 0.4 s in one call
// (docs/technical/TAKI_QUEUE_SCALABILITY.md).
//
// Queue changes are therefore made in as few mutations as possible: one call to build or extend
// the queue, ranges to remove from it. See addToPlaylistLocked() and planQueueRemoval().
//
// The size limit below predates that finding and is kept until the app-level measurements say
// otherwise. Shared with PlaybackStateSerializer's session-restore window.
internal const val MAX_QUEUE_SIZE = 100

// A scattered removal (survivors and removed items interleaved) needs one range per run of
// removed items. Rebuilding the queue around the playing item costs four mutations whatever the
// pattern, so it is only worth it beyond that many ranges.
internal const val MAX_RANGE_REMOVALS = 4

// Issue #19: in-place recovery from a transient network error. These are the Media3 IO error
// codes a Wi-Fi<->mobile handoff or a brief connectivity drop raises once Media3's own load
// retries are exhausted; a permanently missing track surfaces as a different code (see
// trackUnavailable in onPlayerError) and must not be retried.
private val NETWORK_TRANSIENT_ERROR_CODES = intArrayOf(
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
)
private const val MAX_NETWORK_ERROR_RETRIES = 3

// Backoff between re-prepare() attempts: 2s, then 4s, then 8s (NETWORK_ERROR_RETRY_BASE_DELAY_MS
// shifted left by the number of attempts already made). Long enough for a real handoff to
// settle, short enough that a recoverable drop doesn't leave a long silence.
private const val NETWORK_ERROR_RETRY_BASE_DELAY_MS = 2_000L

/**
 * Issue #19 decision, pulled out of [onPlayerError] so it can be unit tested directly. Returns
 * the delay before the next in-place `prepare()` attempt, or null when this error should not be
 * retried (a permanently unavailable track, a non-network error, the user not wanting playback,
 * or the retry budget spent - in which case the caller surfaces the normal error).
 *
 * @param attemptsSoFar how many recovery attempts have already been scheduled for this stall
 */
internal fun networkRecoveryDelayMs(
    errorCode: Int,
    trackUnavailable: Boolean,
    playWhenReady: Boolean,
    attemptsSoFar: Int
): Long? {
    if (trackUnavailable) return null
    if (errorCode !in NETWORK_TRANSIENT_ERROR_CODES) return null
    if (!playWhenReady) return null
    if (attemptsSoFar >= MAX_NETWORK_ERROR_RETRIES) return null
    return NETWORK_ERROR_RETRY_BASE_DELAY_MS shl attemptsSoFar
}

/**
 * Issue #35: whether a scheduled recovery attempt should still run when its backoff elapses. The
 * decision to retry is taken when the error arrives ([networkRecoveryDelayMs]); the user may pause
 * during the wait, and a pending attempt must then be dropped instead of re-preparing the player.
 */
internal fun shouldRunNetworkRecovery(playWhenReady: Boolean): Boolean = playWhenReady

/**
 * The Media Player Manager can forward commands to the Media3 controller as
 * well as switch between different player interfaces (local, remote, cast etc).
 * This class contains everything that is necessary for the Application UI
 * to control the Media Player implementation.
 */
@Suppress("TooManyFunctions")
class MediaPlayerManager(
    private val playbackStateSerializer: PlaybackStateSerializer,
    private val externalStorageMonitor: ExternalStorageMonitor
) : KoinComponent {

    private var created = false
    var suggestedPlaylistName: String? = null
    var keepScreenOn = false
    private var autoPlayStart = false

    private val scrobbler = Scrobbler()

    private val rxBusSubscription: CompositeDisposable = CompositeDisposable()

    private var mainScope = CoroutineScope(Dispatchers.Main)

    // Owns the Sleep Timer's lifecycle - reuses this same headless mainScope rather than a
    // new executor/scope, so it keeps counting across
    // Activity/Fragment destruction, rotation, backgrounding and screen-off. onExpire runs on
    // Dispatchers.Main (mainScope), same as every other Media3 call in this class.
    private val sleepTimerController = SleepTimerController(scope = mainScope) {
        controller?.pause()
        publishSleepTimerState()
    }

    private val addToPlaylistMutex = Mutex()
    private var addToPlaylistCallCount = 0
    private val addToPlaylistDuplicateGuard = DuplicateRequestGuard()

    // Resolved lazily rather than in the constructor: it is only ever read from
    // createMediaController() (via onCreate()), and building it eagerly touches
    // UApp.applicationContext() plus a PackageManager manifest lookup, which makes the class
    // impossible to instantiate in a plain unit test. The value is identical either way.
    private val sessionToken by lazy {
        SessionToken(
            UApp.applicationContext(),
            ComponentName(UApp.applicationContext(), PlaybackService::class.java)
        )
    }

    private var mediaControllerFuture: ListenableFuture<MediaController>? = null

    private var controller: Player? = null

    // Guards against overlapping rebuilds and against rebuilding during our own intentional
    // teardown (releaseController() calls controller.release(), which also fires onDisconnected).
    private var isRebuildingController = false
    private var isReleasingController = false
    private var lastControllerRebuildAt = 0L

    // Fired by Media3 when the controller loses its session (service torn down after an error,
    // session released). Without a rebuild the controller reference stays but every command is
    // dropped - see issue #18. Not called after our own release() because isReleasingController
    // is set first.
    private val mediaControllerListener = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            if (isReleasingController || !created) {
                Timber.i("MediaController disconnected during teardown; not rebuilding")
                return
            }
            Timber.w("MediaController disconnected from session; rebuilding")
            rebuildController()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // Detects a silent decoder stall (issue #17) - see PlaybackStallWatchdog. Driven off the
    // existing checkpoint tick below.
    private val stallWatchdog = PlaybackStallWatchdog()

    // Issue #19: bounded in-place recovery from a transient network error (a Wi-Fi<->mobile
    // handoff or a brief connectivity drop that outlasts Media3's own load retries). prepare()
    // resumes from the saved position; the controller, queue and session are left intact.
    // Cleared the moment playback actually resumes.
    private var networkErrorRetryCount = 0

    /** A bounded #19 recovery attempt is scheduled or in flight (used by the task-removal policy). */
    internal val isNetworkRecoveryPending: Boolean get() = networkErrorRetryCount > 0

    private val playbackErrorReportGate = PlaybackErrorReportGate()

    /** Test seam for the user-visible playback-error message. */
    internal var playbackErrorSink: (Int) -> Unit = ::deliverPlaybackError

    private fun reportPlaybackError(messageId: Int) = playbackErrorSink(messageId)

    private fun deliverPlaybackError(messageId: Int) {
        val context = UApp.applicationContext()
        val text = context.getString(messageId)
        if (!ErrorMessageChannel.post(text)) toast(text, false, context)
    }
    private val networkErrorRetryRunnable = Runnable {
        val c = controller ?: return@Runnable
        // The user paused while this attempt was waiting: there is nothing left to recover, and a
        // paused player must not keep hitting the network (#35). Play re-prepares an idle player.
        if (!shouldRunNetworkRecovery(c.playWhenReady)) {
            Timber.i("Network-error recovery: skipped, playback was paused meanwhile")
            cancelNetworkErrorRecovery()
            return@Runnable
        }
        Timber.i(
            "Network-error recovery: re-preparing (attempt %d/%d)",
            networkErrorRetryCount,
            MAX_NETWORK_ERROR_RETRIES
        )
        c.prepare()
    }

    private fun cancelNetworkErrorRecovery() {
        if (networkErrorRetryCount == 0) return
        networkErrorRetryCount = 0
        mainHandler.removeCallbacks(networkErrorRetryRunnable)
    }

    // Set right before the watchdog's own recovery seek so onPositionDiscontinuity doesn't treat
    // that seek as a user seek and wipe the freshly-set baseline.
    private var ignoreNextSeekDiscontinuityForWatchdog = false

    /**
     * Position changes do not emit regular Media3 state events. Checkpoint while playing so an
     * abrupt process death restores close to the last audible position.
     */
    private val playbackCheckpoint = object : Runnable {
        override fun run() {
            if (isPlaying) serializeCurrentPositionCheckpoint()
            // Runs every tick regardless of isPlaying: a stall makes isPlaying flap, but
            // playWhenReady (checked inside) stays true, so the watchdog still sees it.
            checkForPlaybackStall()
            mainHandler.postDelayed(this, PLAYBACK_CHECKPOINT_INTERVAL)
        }
    }

    private var listeners: Player.Listener = object : Player.Listener {

        /*
         * Log all events
         */
        override fun onEvents(player: Player, events: Player.Events) {
            for (i in 0 until events.size()) {
                Timber.i("Media3 Event, event type: %s", events[i])
            }
        }

        /*
         * This will be called everytime the playlist has changed.
         * We run the event through RxBus in order to throttle them
         */
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            val start = timeline.getFirstWindowIndex(isShufflePlayEnabled)
            Timber.w("On timeline changed. First shuffle play at index: %s", start)
            deferredPlay?.let {
                Timber.w("Executing deferred shuffle play")
                it()
                deferredPlay = null
            }
            // While a bulk chunked addMediaItems() is in progress (see
            // withTimelinePublishSuppressed), this fires once per chunk with an
            // ever-growing timeline - walking and converting it every time turns an
            // O(n) publish into an O(n^2) one and is what actually freezes the UI for
            // several seconds on a large album, even though the chunking already
            // prevents a hard ANR. Skip here; withTimelinePublishSuppressed publishes
            // once with the final timeline instead.
            if (isBulkAddInProgress) return
            // A source update only refreshes what the player learned about the items it already has
            // (a duration, seekability): the queue is the same, so converting every item again and
            // publishing the identical list would be wasted work. Anything else is published.
            if (isRedundantSourceUpdate(timeline, reason, lastPublishedPlaylist)) return
            publishCurrentPlaylist(timeline)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_IDLE) playbackErrorReportGate.clear()
            playerStateChangedHandler()
            publishPlaybackState()
            // The queue reaching its natural end (no next item to auto-transition to) is the
            // other "end of track" completion path besides onMediaItemTransition below - see
            // SleepTimerController.onTrackFinishedNaturally's doc.
            if (playbackState == Player.STATE_ENDED) {
                sleepTimerController.onTrackFinishedNaturally()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                PerfMetrics.mark("playback_started")
                // Playback resumed on its own (or the user resumed it): drop any pending
                // network-error recovery so a fresh, unrelated error later starts from zero.
                cancelNetworkErrorRecovery()
            }
            playerStateChangedHandler()
            publishPlaybackState()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // TRANSITION_REASON_AUTO means that the previous track finished playing and a new one has started.
            if (reason == MEDIA_ITEM_TRANSITION_REASON_AUTO && cachedMediaItem != null) {
                scrobbler.scrobble(cachedMediaItem?.toTrack(), true)
            }
            // Only AUTO (natural progression) and REPEAT (repeat-one looping the same track)
            // count as the current track "finishing" for the Sleep Timer's end-of-track mode.
            // MEDIA_ITEM_TRANSITION_REASON_SEEK (a manual Next/track tap) must NOT reach here -
            // see SleepTimerController.onTrackFinishedNaturally's doc for why.
            if (reason == MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == MEDIA_ITEM_TRANSITION_REASON_REPEAT
            ) {
                sleepTimerController.onTrackFinishedNaturally()
            }
            cachedMediaItem = mediaItem
            // New track -> the stall watchdog's position baseline is meaningless now, and any
            // network-error recovery was aimed at the previous item.
            stallWatchdog.reset()
            cancelNetworkErrorRecovery()
            playbackErrorReportGate.clear()
            // Issue #30: Next/Previous/queue tap after a source error only moves the index; the
            // player stays idle until prepare() is called. playWhenReady is kept by Media3, so
            // this resumes playback only if the user was playing. Healthy skips never match.
            val c = controller
            if (mediaItem != null && c != null &&
                shouldPrepareAfterTransition(reason, c.playerError != null, c.playbackState)
            ) {
                Timber.i("Skipped away from a failed item; preparing the new current item")
                c.prepare()
            }
            publishPlaybackState()
        }

        /*
         * If the same item is contained in a playlist multiple times directly after each
         * other, Media3 on emits a PositionDiscontinuity event.
         * Can be removed if https://github.com/androidx/media/issues/68 is fixed.
         */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            // A user seek moves the play head, so the watchdog baseline has to be dropped or the
            // jump reads as a stall on the next tick. Our own recovery seek is exempt - it sets
            // its own baseline and must be allowed to escalate if it didn't help.
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                if (ignoreNextSeekDiscontinuityForWatchdog) {
                    ignoreNextSeekDiscontinuityForWatchdog = false
                } else {
                    stallWatchdog.reset()
                }
            }
            playerStateChangedHandler()
            publishPlaybackState()
        }

        override fun onPlayerError(error: PlaybackException) {
            // The user should see that something went wrong, not why (exception classes, HTTP
            // codes, backend details stay in the log) -- previously only Jukebox errors got any
            // feedback at all, and even that passed the raw Media3 error code as if it were a
            // string resource id, which throws Resources.NotFoundException instead of showing a
            // message.
            Timber.w(error.toString())

            // A track whose id no longer resolves on the server (file renamed/moved, library not
            // rescanned) surfaces here as an invalid content type (the stream data source rejects
            // the Subsonic error envelope), a 404, or an unrecognised container. Point the user at
            // the fix -- refreshing the album re-fetches the current ids -- rather than the generic
            // "couldn't play" message.
            val trackUnavailable =
                classifyPlaybackError(error.errorCode) == PlaybackErrorKind.TRACK_UNAVAILABLE

            // Issue #19: a transient network error (Wi-Fi<->mobile handoff, brief drop) that
            // outlasted Media3's own load retries. As long as the user still wants playback,
            // re-prepare() in place on a short backoff instead of surfacing an error and
            // wedging - no controller / queue / session rebuild. onIsPlayingChanged clears the
            // counter once playback actually comes back; the budget stops a dead network from
            // retrying forever.
            val recoveryDelayMs = networkRecoveryDelayMs(
                errorCode = error.errorCode,
                trackUnavailable = trackUnavailable,
                playWhenReady = controller?.playWhenReady == true,
                attemptsSoFar = networkErrorRetryCount
            )
            if (recoveryDelayMs != null) {
                networkErrorRetryCount++
                Timber.w(
                    "Transient network error (%s); recovery attempt %d/%d in %d ms",
                    error.errorCodeName,
                    networkErrorRetryCount,
                    MAX_NETWORK_ERROR_RETRIES,
                    recoveryDelayMs
                )
                mainHandler.removeCallbacks(networkErrorRetryRunnable)
                mainHandler.postDelayed(networkErrorRetryRunnable, recoveryDelayMs)
                return
            }
            // A network error that used up its retry budget falls through to the message below;
            // reset so a later, unrelated error starts fresh.
            if (error.errorCode in NETWORK_TRANSIENT_ERROR_CODES) cancelNetworkErrorRecovery()

            val messageId =
                if (trackUnavailable) {
                    R.string.download_play_error_track_unavailable
                } else {
                    R.string.download_play_error
                }

            // One message per failed attempt (see PlaybackErrorReportGate). #30: delivered through
            // the app's error sheet when a UI host is attached - it stays until dismissed, unlike
            // a toast that is easy to miss - and falls back to a toast otherwise.
            if (playbackErrorReportGate.shouldReport(controller?.currentMediaItem?.mediaId)) {
                reportPlaybackError(messageId)
            }

            // The id no longer resolves server-side (file moved/renamed, library not rescanned).
            // Drop the stale cached album/track rows so the next fetch re-resolves to the current
            // ids instead of replaying the same failing request (issue #18, Problem 2).
            if (trackUnavailable) {
                val albumId = controller?.currentMediaItem?.toTrack()?.albumId
                if (albumId != null) {
                    mainScope.launch {
                        try {
                            getMusicService().invalidateAlbumCache(albumId)
                        } catch (e: Exception) {
                            Timber.w(e, "Failed to invalidate stale album cache for %s", albumId)
                        }
                    }
                }
            }

            if (isJukeboxEnabled) {
                isJukeboxEnabled = false
            }
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            val timeline: Timeline = controller!!.currentTimeline
            var windowIndex = timeline.getFirstWindowIndex(true)
            var count = 0
            Timber.d("Shuffle: windowIndex: $windowIndex, at: $count")
            while (windowIndex != C.INDEX_UNSET) {
                count++
                windowIndex = timeline.getNextWindowIndex(
                    windowIndex,
                    REPEAT_MODE_OFF,
                    true
                )
                Timber.d("Shuffle: windowIndex: $windowIndex, at: $count")
            }
            publishPlaybackState()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            publishPlaybackState()
        }
    }

    private var deferredPlay: (() -> Unit)? = null

    // Guards against the O(n^2) UI freeze described in the onTimelineChanged listener
    // above. Internal (not private) so MediaLibrarySessionCallback.shuffleCurrentPlaylist()
    // can use the same suppression for its own chunked addMediaItems() call - it shares
    // the same underlying Player and listener.
    private var isBulkAddInProgress = false

    // The list last handed to RxBus.playlistPublisher (which keeps it as its replay value anyway). Only
    // used to recognize a timeline update that leaves the published queue as it is; never read as data.
    private var lastPublishedPlaylist: List<Track>? = null

    private fun publishCurrentPlaylist(timeline: Timeline?) {
        val playlist = Util.getPlayListFromTimeline(timeline, false).map(MediaItem::toTrack)
        lastPublishedPlaylist = playlist
        RxBus.playlistPublisher.onNext(playlist)
    }

    /**
     * Runs [block] with the expensive per-chunk timeline publish suppressed, then publishes
     * once with the final timeline. Use around any queue mutation made from a coroutine.
     */
    internal suspend fun withTimelinePublishSuppressed(block: suspend () -> Unit) {
        isBulkAddInProgress = true
        RxBus.queueLoadingPublisher.onNext(true)
        try {
            block()
        } finally {
            isBulkAddInProgress = false
            publishCurrentPlaylist(controller?.currentTimeline)
            RxBus.queueLoadingPublisher.onNext(false)
        }
    }

    /**
     * Synchronous counterpart of [withTimelinePublishSuppressed] for callers that aren't
     * suspend functions (e.g. [removeIncompleteTracksFromPlaylist], invoked directly from an
     * RxJava subscription). Same suppress-then-publish-once behavior; see that function's doc
     * for why this matters. removeMediaItem() is a single synchronous call with no chunking
     * concern of its own here, only the listener's per-call timeline walk.
     */
    private fun withTimelinePublishSuppressedSync(block: () -> Unit) {
        isBulkAddInProgress = true
        RxBus.queueLoadingPublisher.onNext(true)
        try {
            block()
        } finally {
            isBulkAddInProgress = false
            publishCurrentPlaylist(controller?.currentTimeline)
            RxBus.queueLoadingPublisher.onNext(false)
        }
    }

    private var cachedMediaItem: MediaItem? = null

    /**
     * Starts the manager: connects the [MediaController] and attaches [listeners] (stall watchdog,
     * network recovery, scrobbling, error handling, queue persistence ticks). [onCreated] runs once
     * the controller is connected; [onFailed] runs instead if it cannot be connected, after the
     * half-started state has been torn down so a later call can start again.
     */
    fun onCreate(onFailed: () -> Unit = {}, onCreated: () -> Unit) {
        if (created) return
        externalStorageMonitor.onCreate { reset() }

        createMediaController(onCreated, onFailed)

        rxBusSubscription += RxBus.activeServerChangingObservable
            // All interaction with the Media3 needs to happen on the main thread
            .subscribeOn(RxBus.mainThread())
            .subscribe { oldServer ->
                if (oldServer != OFFLINE_DB_ID) {
                    // When the server changes, the playlist can retain the downloaded songs.
                    // Incomplete songs should be removed as the new server won't recognise them.
                    removeIncompleteTracksFromPlaylist()
                    DownloadService.requestStop()
                }
                if (controller is JukeboxMediaPlayer) {
                    // When the server changes, the Jukebox should be released.
                    // The new server won't understand the jukebox requests of the old one.
                    switchToLocalPlayer()
                }
            }

        rxBusSubscription += RxBus.activeServerChangedObservable.subscribe {
            val jukebox = it.jukeboxByDefault
            // Remove all songs when changing servers before turning on Jukebox.
            // Jukebox wouldn't find the songs on the new server.
            if (jukebox) controller?.clearMediaItems()
            // Update the Jukebox state as the new server requires
            isJukeboxEnabled = jukebox
        }

        rxBusSubscription += RxBus.throttledPlaylistObservable
            // All interaction with the Media3 needs to happen on the main thread
            .subscribeOn(RxBus.mainThread())
            .subscribe {
                serializeCurrentSession()
            }

        rxBusSubscription += RxBus.throttledPlayerStateObservable
            // All interaction with the Media3 needs to happen on the main thread
            .subscribeOn(RxBus.mainThread())
            .subscribe {
                serializeCurrentSession()
            }

        rxBusSubscription += RxBus.shutdownCommandObservable.subscribe {
            clear(false)
            onDestroy()
        }

        rxBusSubscription += RxBus.stopServiceCommandObservable.subscribe {
            clear(false)
            onDestroy()
        }

        rxBusSubscription += RxBus.ratingSubmitterObservable.subscribe {
            // Ensure correct thread
            mainScope.launch {
                val mediaItem =
                    playlist.firstOrNull { item -> item.getTrackId() == it.id } ?: return@launch
                if (it.rating is HeartRating) {
                    mediaItem.setStarred(it.rating.isHeart)
                }
                if (it.rating is StarRating) {
                    mediaItem.setRating(it.rating.starRating.toInt())
                }
                mediaItem.toTrack() // Update item in Converter cache
            }
        }

        // Ensures a subscriber that opens before the user ever touches the Sleep Timer still
        // gets a value from the replay(1) buffer instead of nothing.
        publishSleepTimerState()

        created = true
        Timber.i("MediaPlayerController started")
    }

    private fun createMediaController(onCreated: () -> Unit, onFailed: (() -> Unit)? = null) {
        // Clear any teardown flag left over from a previous lifecycle so disconnects in this one
        // are still recovered.
        isReleasingController = false
        mediaControllerFuture = MediaController.Builder(
            UApp.applicationContext(),
            sessionToken
        )
            // Specify mainThread explicitly
            .setApplicationLooper(Looper.getMainLooper())
            .setListener(mediaControllerListener)
            .buildAsync()

        mediaControllerFuture?.addListener({
            val connected = try {
                mediaControllerFuture?.get()
            } catch (e: ExecutionException) {
                Timber.e(e, "MediaController could not connect to the PlaybackService")
                null
            } catch (e: CancellationException) {
                Timber.e(e, "MediaController connection was cancelled")
                null
            }
            if (connected == null) {
                if (onFailed != null) {
                    // First start: leave nothing half-initialized behind.
                    abortCreate()
                    onFailed()
                } else {
                    // A rebuild of an established manager keeps its state and simply retries on
                    // the next command (see rebuildControllerIfDisconnected).
                    isRebuildingController = false
                }
                return@addListener
            }
            controller = connected

            Timber.i("MediaController Instance received")
            controller?.addListener(listeners)
            isRebuildingController = false
            mainHandler.removeCallbacks(playbackCheckpoint)
            mainHandler.postDelayed(playbackCheckpoint, PLAYBACK_CHECKPOINT_INTERVAL)
            onCreated()
            Timber.i("MediaPlayerController creation complete")
        }, MoreExecutors.directExecutor())
    }

    /**
     * Undoes a start whose controller never connected, so the manager is not left half-initialized
     * (subscriptions and a `created` flag without a controller) and a later [onCreate] can retry.
     */
    private fun abortCreate() {
        rxBusSubscription.clear()
        mainHandler.removeCallbacks(playbackCheckpoint)
        externalStorageMonitor.onDestroy()
        mediaControllerFuture = null
        isRebuildingController = false
        created = false
    }

    /**
     * Tears down the (dead) [controller] and builds a fresh one bound to the session. Rebuilding
     * via [MediaController.Builder] also restarts the [PlaybackService] if it was stopped, so a
     * single track error can't leave playback permanently wedged (issue #18). Safe to call from
     * any transport path; a rebuild already in flight, or one less than
     * [CONTROLLER_REBUILD_MIN_INTERVAL_MS] ago, is a no-op.
     */
    private fun rebuildController() {
        if (isRebuildingController) return
        val now = System.currentTimeMillis()
        if (now - lastControllerRebuildAt < CONTROLLER_REBUILD_MIN_INTERVAL_MS) {
            Timber.w("Skipping MediaController rebuild - last attempt was too recent")
            return
        }
        isRebuildingController = true
        lastControllerRebuildAt = now
        Timber.i("Rebuilding MediaController after disconnect")

        val dead = controller
        controller = null
        (dead as? MediaController)?.let {
            it.removeListener(listeners)
            it.release()
        }
        mediaControllerFuture?.let { MediaController.releaseFuture(it) }
        mediaControllerFuture = null

        createMediaController(onCreated = {})
    }

    /**
     * Suspend guard for the queue-update path: if the controller is disconnected, rebuild it and
     * wait for the new one to connect so the in-flight Play actually reaches a live session
     * instead of being dropped. Returns false if no usable controller is available.
     */
    private suspend fun ensureControllerConnected(): Boolean {
        val current = controller
        if (current == null) return false
        if (current !is MediaController || current.isConnected) return true

        Timber.w("MediaController disconnected; rebuilding before queue update")
        rebuildController()
        val future = mediaControllerFuture ?: return false
        val rebuilt = try {
            withTimeoutOrNull(CONTROLLER_REBUILD_TIMEOUT_MS) { future.await() }
        } catch (e: Exception) {
            Timber.w(e, "Rebuilt MediaController failed to connect")
            null
        }
        return rebuilt?.isConnected == true
    }

    /**
     * Sync counterpart of [ensureControllerConnected] for the fire-and-forget transport methods:
     * kicks off a rebuild if the controller is disconnected. The current call is still dropped,
     * but the next one lands on a live session instead of wedging forever.
     */
    private fun rebuildControllerIfDisconnected() {
        val current = controller
        if (current is MediaController && !current.isConnected) {
            Timber.w("MediaController disconnected; rebuilding")
            rebuildController()
        }
    }

    private fun playerStateChangedHandler() {
        val currentPlaying = controller?.currentMediaItem?.toTrack() ?: return

        when (playbackState) {
            Player.STATE_READY -> {
                if (isPlaying) {
                    scrobbler.scrobble(currentPlaying, false)
                }
            }

            // STATE_ENDED is only signaled if the whole playlist completes. Scrobble the last song.
            Player.STATE_ENDED -> {
                scrobbler.scrobble(currentPlaying, true)
            }
        }
    }

    fun addListener(listener: Player.Listener) {
        controller?.addListener(listener)
    }

    private fun publishPlaybackState() {
        val newState = RxBus.StateWithTrack(
            track = currentMediaItem?.toTrack(),
            index = if (isShufflePlayEnabled) getCurrentShuffleIndex() else currentMediaItemIndex,
            isPlaying = isPlaying,
            state = playbackState
        )
        RxBus.playerStatePublisher.onNext(newState)
        Timber.i("New PlaybackState: %s", newState)
    }

    fun onDestroy() {
        if (!created) return

        // First stop listening to events. clear(), not dispose(): a disposed CompositeDisposable
        // silently drops every later add(), which left the next session (the service is stopped
        // and restarted within one process) without queue persistence or server-change handling.
        rxBusSubscription.clear()
        mainHandler.removeCallbacks(playbackCheckpoint)
        mainHandler.removeCallbacks(networkErrorRetryRunnable)
        stallWatchdog.reset()
        // Covers swipe-away/force-stop/service shutdown (this is reached via
        // shutdownCommandObservable/stopServiceCommandObservable) - cancel(), not expire(), so
        // no late pause() call races the teardown already in progress.
        sleepTimerController.cancel()
        releaseController()

        // Shutdown the rest
        externalStorageMonitor.onDestroy()
        DownloadService.requestStop()
        created = false
        Timber.i("MediaPlayerManager destroyed")
    }

    // True from the start of restore() until the saved index/position has been applied. The controller
    // applies the seek asynchronously, so a queue event arriving in between would persist the player's
    // transient index 0 / position 0 over the very checkpoint being restored.
    @Volatile
    private var restoringSession = false

    @Synchronized
    fun restore(state: PlaybackState, autoPlay: Boolean, onRestored: Runnable? = null) {
        PerfMetrics.mark("session_restore_start:songs=" + state.songs.size)
        restoringSession = true
        repeatMode = state.repeatMode
        isShufflePlayEnabled = state.shufflePlay

        // addToPlaylist() only launches the add - it doesn't wait for it to finish, since
        // addToPlaylistLocked() converts the tracks off the main thread first. Calling seekTo()
        // right after it used
        // to race that coroutine: the controller's timeline was still empty when seekTo() ran,
        // so its empty-timeline guard silently dropped the seek, and playback then defaulted to
        // index 0 once the items actually landed. Restoring a session with more than a handful
        // of songs reliably reproduced this (a 50-song queue always restored to track 0 instead
        // of the persisted index/position). Awaiting addToPlaylistLocked() in the same coroutine
        // before seeking fixes the race.
        mainScope.launch {
            try {
                addToPlaylistMutex.withLock {
                    addToPlaylistLocked(
                        songs = state.songs,
                        autoPlay = false,
                        shuffle = false,
                        insertionMode = InsertionMode.APPEND,
                        startIndex = null,
                        startPositionMs = 0
                    )
                }

                applyRestoredShuffleOrder(state)

                if (state.currentPlayingIndex != -1) {
                    seekTo(state.currentPlayingIndex, state.currentPlayingPosition)
                    prepare()

                    if (autoPlay) {
                        play()
                    }
                }
            } finally {
                restoringSession = false
            }

            autoPlayStart = false
            // The queue is now really in the player (issue #37): playback resumption waits on it.
            onRestored?.run()
        }
    }

    /**
     * Gives the player the play order the session was saved with. Adding the restored queue to an empty
     * player makes Media3 place every item at a random spot in the shuffle order, which loses the order
     * the user was listening in. The saved order is applied only when it is a complete order of exactly
     * this queue; without one (a session saved before orders were recorded, a queue cut to the size
     * limit, a refused order) the player keeps the order it made, as it always did.
     */
    private fun applyRestoredShuffleOrder(state: PlaybackState) {
        if (!state.shufflePlay) return
        if (!isValidShuffleOrder(state.shuffleOrder, state.songs.map { it.id }, state.shuffleOrderFingerprint)) return
        RxBus.shufflePlayPublisher.onNext(
            RxBus.ShufflePlay(
                enabled = true,
                order = state.shuffleOrder,
                orderFingerprint = state.shuffleOrderFingerprint
            )
        )
    }

    @Synchronized
    fun play(index: Int) {
        rebuildControllerIfDisconnected()
        controller?.seekTo(index, 0L)
        controller?.prepare()
        controller?.play()
    }

    @Synchronized
    fun play() {
        rebuildControllerIfDisconnected()
        controller?.prepare()
        controller?.play()
    }

    @Synchronized
    fun prepare() {
        controller?.prepare()
    }

    @Synchronized
    fun resumeOrPlay() {
        rebuildControllerIfDisconnected()
        controller?.play()
    }

    @Synchronized
    fun togglePlayPause() {
        rebuildControllerIfDisconnected()
        if (playbackState == Player.STATE_IDLE) autoPlayStart = true
        if (controller?.isPlaying == true) {
            controller?.pause()
        } else {
            controller?.play()
        }
    }

    @Synchronized
    fun seekTo(position: Int) {
        if (controller?.currentTimeline?.isEmpty != false) return
        Timber.i("SeekTo: %s", position)
        controller?.seekTo(position.toLong())
    }

    @Synchronized
    fun seekTo(index: Int, position: Int) {
        // This case would throw an exception in Media3. It can happen when an inconsistent state is saved.
        if (controller?.currentTimeline?.isEmpty != false ||
            index >= controller!!.currentTimeline.windowCount
        ) {
            return
        }

        Timber.i("SeekTo: %s %s", index, position)
        controller?.seekTo(index, position.toLong())
    }

    fun seekForward() {
        controller?.seekForward()
    }

    fun seekBack() {
        controller?.seekBack()
    }

    @Synchronized
    fun pause() {
        controller?.pause()
    }

    @Synchronized
    fun stop() {
        controller?.stop()
    }

    val sleepTimerState: SleepTimerState
        get() = sleepTimerController.state

    /** Arms the Sleep Timer to pause after [minutes], replacing whatever was armed before. */
    fun setSleepTimer(minutes: Int) {
        sleepTimerController.setDuration(minutes)
        publishSleepTimerState()
    }

    /** Arms the Sleep Timer to pause at the next natural end of the current track. */
    fun setSleepTimerEndOfTrack() {
        sleepTimerController.setEndOfTrack()
        publishSleepTimerState()
    }

    /** Cancels the Sleep Timer, if armed. Playback is left untouched. */
    fun cancelSleepTimer() {
        sleepTimerController.cancel()
        publishSleepTimerState()
    }

    private fun publishSleepTimerState() {
        RxBus.sleepTimerStatePublisher.onNext(sleepTimerController.state)
    }

    fun addToPlaylist(
        songs: List<Track>,
        autoPlay: Boolean,
        shuffle: Boolean,
        insertionMode: InsertionMode,
        startIndex: Int? = null,
        startPositionMs: Int = 0
    ) {
        // Guards against a rapid repeated tap re-triggering the exact same queue rebuild
        // before the first tap's request finished. On a large album, this was measured to
        // double the wait before playback starts, since the second request would just
        // discard and redo the first one's work.
        val signature =
            "$insertionMode:$startIndex:$startPositionMs:${songs.size}:" +
                "${songs.firstOrNull()?.id}:${songs.lastOrNull()?.id}"
        if (!addToPlaylistDuplicateGuard.begin(signature)) {
            PerfMetrics.mark("add_to_playlist:duplicate_skipped:$signature")
            Timber.i("Ignoring duplicate addToPlaylist call already in flight: %s", signature)
            return
        }

        val callIndex = ++addToPlaylistCallCount
        PerfMetrics.mark(
            "add_to_playlist:$callIndex:call:songs=${songs.size}:mode=$insertionMode"
        )
        mainScope.launch {
            try {
                val waitToken = PerfMetrics.start("add_to_playlist:$callIndex:mutex_wait")
                addToPlaylistMutex.withLock {
                    PerfMetrics.end("add_to_playlist:$callIndex:mutex_wait", waitToken)
                    val execToken = PerfMetrics.start("add_to_playlist:$callIndex:locked")
                    addToPlaylistLocked(
                        songs = songs,
                        autoPlay = autoPlay,
                        shuffle = shuffle,
                        insertionMode = insertionMode,
                        startIndex = startIndex,
                        startPositionMs = startPositionMs
                    )
                    PerfMetrics.end("add_to_playlist:$callIndex:locked", execToken)
                }
            } finally {
                addToPlaylistDuplicateGuard.end(signature)
            }
        }
    }

    private suspend fun addToPlaylistLocked(
        songs: List<Track>,
        autoPlay: Boolean,
        shuffle: Boolean,
        insertionMode: InsertionMode,
        startIndex: Int?,
        startPositionMs: Int
    ) {
        // The controller can be left disconnected after a playback error tore the session down
        // (issue #18); rebuild and wait for it here so this Play reaches a live session instead
        // of every command being dropped with "The controller is not connected".
        if (!ensureControllerConnected()) {
            Timber.w("No connected MediaController available; aborting queue update")
            return
        }

        // A queue-replacing call is authoritative about shuffle: "Play" (shuffle = false) must
        // start sequentially from the first track and must never inherit a shuffle mode left on
        // by a previous queue/album. Clearing it here is safe on the about-to-be-replaced queue
        // and also covers the queue-already-matches fast path below; turning shuffle *on* is
        // still deferred until after the items are added (media3 issue #480).
        if (insertionMode == InsertionMode.CLEAR && !shuffle && isShufflePlayEnabled) {
            isShufflePlayEnabled = false
        }

        // If the caller wants to replace the queue with the exact list that's already loaded
        // (e.g. tapping a different track within the album/list that's currently playing),
        // there is nothing to rebuild - just move the play position. Rebuilding would mean
        // converting every Track to a MediaItem and re-inserting them all in chunks, which on
        // a large album is not free (measured: ~22s for a 5,517-song album). Shuffle is
        // excluded because the caller is explicitly asking for a fresh shuffle order.
        if (insertionMode == InsertionMode.CLEAR && !shuffle && queueAlreadyMatches(songs)) {
            PerfMetrics.mark("add_to_playlist:same_queue_seek:songs=${songs.size}")
            Timber.i("addToPlaylist: queue already matches, seeking instead of rebuilding")
            // "Play" with no explicit startIndex is a command: land at index 0 and start, even
            // if this exact queue is already loaded and playing (e.g. Album Play pressed after
            // Album Shuffle). startPlaybackAt(null, ...) would no-op while already playing, so
            // resolve the implicit "from the top" to index 0 here.
            val resolvedStartIndex = startIndex ?: if (autoPlay) 0 else null
            startPlaybackAt(resolvedStartIndex, startPositionMs, autoPlay)
            return
        }

        val (songs, startIndex) = capQueueSize(songs, startIndex)

        // A queue-replacing request whose start is already known is handed to the player in one
        // call, items and start position together (see atomicQueueStartIndex() for when that is).
        val atomicStart = atomicQueueStartIndex(
            insertionMode = insertionMode,
            startIndex = startIndex,
            autoPlay = autoPlay,
            shuffle = shuffle,
            jukebox = isJukeboxEnabled,
            queueSize = songs.size
        )

        var insertAt = 0

        when (insertionMode) {
            // The atomic replacement below drops the old queue itself; the only other thing
            // clear() does for the user is cancel the Sleep Timer.
            InsertionMode.CLEAR -> if (atomicStart == null) clear() else cancelSleepTimer()

            InsertionMode.APPEND -> insertAt = mediaItemCount

            InsertionMode.AFTER_CURRENT -> {
                // Must never be larger than the count of items (especially when empty)
                insertAt = (currentMediaItemIndex + 1).coerceAtMost(mediaItemCount)
            }
        }

        // Building MediaItems is pure CPU work with no Media3 call involved, so it's
        // safe to do off the main thread even for a list of thousands of tracks.
        val mediaItems: List<MediaItem> = withContext(Dispatchers.Default) {
            songs.toMediaItems()
        }

        Timber.w("Adding ${mediaItems.size} media items")

        // One mutation, whatever the size: every timeline change republishes the whole queue to
        // the platform session, so adding in chunks multiplied that cost by the number of chunks.
        withTimelinePublishSuppressed {
            if (atomicStart != null) {
                controller?.setMediaItems(mediaItems, atomicStart, startPositionMs.toLong())
            } else {
                controller?.addMediaItems(insertAt, mediaItems)
            }
        }

        // There is a bug in media3 ( https://github.com/androidx/media/issues/480 ),
        // so we must first add the tracks, and then enable shuffle.
        //
        // A queue-replacing shuffle (Album / collection "Shuffle") asks PlaybackService for a
        // full reshuffle so the first played window is genuinely random rather than pinned to
        // track 0; APPEND / AFTER_CURRENT keep the current-track-pinned behavior. startPlaybackAt()
        // then starts at currentTimeline.getFirstWindowIndex(shuffle) - the shuffled order's
        // first window - it is not forced to index 0.
        if (shuffle) {
            RxBus.shufflePlayPublisher.onNext(
                RxBus.ShufflePlay(
                    enabled = true,
                    reshuffleAll = insertionMode == InsertionMode.CLEAR
                )
            )
            controller?.shuffleModeEnabled = true
        }

        prepare()

        if (atomicStart != null) {
            // The player is already positioned on the requested item; all that is left is to
            // start it. (A seek here would only restart the load that has just begun.)
            controller?.play()
        } else {
            startPlaybackAt(startIndex, startPositionMs, autoPlay)
        }
    }

    /**
     * Caps [songs] to [MAX_QUEUE_SIZE], windowed around [startIndex] (or from the start if
     * null), adjusting [startIndex] to its new position. See MAX_QUEUE_SIZE.
     * No-op (and silent) when [songs] already fits.
     */
    private fun capQueueSize(songs: List<Track>, startIndex: Int?): Pair<List<Track>, Int?> {
        if (songs.size <= MAX_QUEUE_SIZE) return songs to startIndex

        val safeIndex = startIndex?.coerceIn(0, songs.lastIndex) ?: 0
        val start = (safeIndex - MAX_QUEUE_SIZE / 2).coerceIn(0, songs.size - MAX_QUEUE_SIZE)
        Timber.w("Limiting queue from %d to %d tracks", songs.size, MAX_QUEUE_SIZE)

        // capQueueSize() only runs on the Main dispatcher (called from addToPlaylistLocked,
        // itself inside mainScope.launch), so toast() can be called directly here.
        toast(
            UApp.applicationContext().getString(R.string.queue_size_limited, MAX_QUEUE_SIZE, songs.size),
            UApp.applicationContext()
        )

        return songs.subList(start, start + MAX_QUEUE_SIZE).toList() to
            startIndex?.let { it - start }
    }

    /**
     * True if the currently loaded queue already contains exactly [songs], in the same order.
     */
    private fun queueAlreadyMatches(songs: List<Track>): Boolean {
        if (mediaItemCount != songs.size) return false
        for (i in songs.indices) {
            if (getMediaItemAt(i)?.getTrackId() != songs[i].id) return false
        }
        return true
    }

    private fun startPlaybackAt(startIndex: Int?, startPositionMs: Int, autoPlay: Boolean) {
        if (startIndex != null) {
            // Caller wants playback to start at a specific item (optionally at a specific
            // position within it, e.g. resuming a bookmark) instead of the autoPlay/shuffle
            // behavior below.
            if (startPositionMs > 0) {
                controller?.seekTo(startIndex, startPositionMs.toLong())
                controller?.play()
            } else {
                play(startIndex)
            }
            return
        }

        // Playback doesn't start correctly when the player is in STATE_ENDED.
        // So we need to call seek before (this is what play(0,0)) does.
        // We can't just use play(0,0) then all random playlists will start with the first track.
        // Additionally the shuffle order becomes clear on after some time, so we need to wait for
        // the right event, and can start playback only then.
        if (autoPlay && controller?.isPlaying != true) {
            if (isShufflePlayEnabled) {
                deferredPlay = {
                    val start = controller?.currentTimeline
                        ?.getFirstWindowIndex(isShufflePlayEnabled) ?: 0
                    Timber.i("Deferred shuffle play starting now at index: %s", start)
                    play(start)
                }
            } else {
                play(0)
            }
        }
    }

    private suspend fun addToPlaylistAsync(
        songs: List<Track>,
        autoPlay: Boolean,
        shuffle: Boolean,
        insertionMode: InsertionMode
    ) {
        withContext(Dispatchers.Main) {
            addToPlaylist(
                songs = songs,
                autoPlay = autoPlay,
                shuffle = shuffle,
                insertionMode = insertionMode
            )
        }
    }

    @Suppress("LongParameterList")
    fun playTracksAndToast(
        fragment: Fragment,
        insertionMode: InsertionMode,
        tracks: List<Track> = listOf(),
        id: String? = null,
        name: String? = "",
        isDirectory: Boolean = true,
        shuffle: Boolean = false,
        isArtist: Boolean = false
    ) {
        fragment.launchWithToast {
            val list: List<Track> =
                tracks.ifEmpty {
                    requireNotNull(id)
                    DownloadUtil.getTracksFromServerAsync(isArtist, id, isDirectory, name)
                }

            addToPlaylistAsync(
                songs = list,
                insertionMode = insertionMode,
                autoPlay = (insertionMode == InsertionMode.CLEAR),
                shuffle = shuffle
            )

            when (insertionMode) {
                InsertionMode.AFTER_CURRENT ->
                    quantize(R.plurals.n_songs_added_after_current, list)

                InsertionMode.APPEND ->
                    quantize(R.plurals.n_songs_added_to_end, list)

                InsertionMode.CLEAR ->
                    quantize(R.plurals.n_songs_added_play_now, list)
            }
        }
    }

    private fun quantize(resId: Int, tracks: List<Track>): String =
        UApp.applicationContext().resources.getQuantityString(
            resId,
            tracks.size,
            tracks.size
        )

    @set:Synchronized
    var isShufflePlayEnabled: Boolean
        get() = controller?.shuffleModeEnabled == true
        set(enabled) {
            Timber.i("Shuffle is now enabled: %s", enabled)
            // reshuffleAll = false: keep the current track pinned (Now Playing toggle, restore,
            // the deterministic Album-Play clear). A whole-queue shuffle goes through
            // addToPlaylistLocked() instead, which requests reshuffleAll = true.
            RxBus.shufflePlayPublisher.onNext(RxBus.ShufflePlay(enabled))
            controller?.shuffleModeEnabled = enabled
        }

    @Synchronized
    fun toggleShuffle(): Boolean {
        isShufflePlayEnabled = !isShufflePlayEnabled
        return isShufflePlayEnabled
    }

    /**
     * Returns an estimate of the percentage in the current content up to which data is
     * buffered, or 0 if no estimate is available.
     */
    @get:IntRange(from = 0, to = 100)
    val bufferedPercentage: Int
        get() = controller?.bufferedPercentage ?: 0

    @Synchronized
    fun moveItemInPlaylist(oldPos: Int, newPos: Int) {
        // moveMediaItem() takes playlist (unshuffled) indices, but callers pass play-order
        // positions. While shuffled those differ, so the move would relocate a different track
        // (#29). Reordering is therefore a no-op under Shuffle; Up Next disables it as well.
        if (!isQueueReorderAllowed(isShufflePlayEnabled)) {
            Timber.w("Ignoring queue reorder %d -> %d while Shuffle is on", oldPos, newPos)
            return
        }
        controller?.moveMediaItem(oldPos, newPos)
    }

    @set:Synchronized
    var repeatMode: Int
        get() = controller?.repeatMode ?: 0
        set(newMode) {
            controller?.repeatMode = newMode
        }

    @Synchronized
    @JvmOverloads
    fun clear(serialize: Boolean = true) {
        controller?.clearMediaItems()
        cancelSleepTimer()

        if (controller != null && serialize) {
            playbackStateSerializer.serializeAsync(
                listOf(),
                -1,
                0,
                isShufflePlayEnabled,
                repeatMode
            )
        }
    }

    @Synchronized
    fun removeIncompleteTracksFromPlaylist() {
        val list = playlist.toList()

        // Switching away from a server drops songs the new server / Offline can't play. The one
        // item Media3 is actively playing is kept even when it isn't a finished download: its
        // data source and buffer are already open and must keep playing until they run dry
        // (issue #2). Every other non-downloaded item still goes, so nothing new can be streamed
        // after the switch - the next track plays only if it is genuinely available offline.
        val toRemove = incompleteTrackIndicesToRemove(
            downloaded = DownloadService.areDownloaded(list.map { it.toTrack() }),
            currentIndex = currentMediaItemIndex
        )
        val plan = planQueueRemoval(
            ascendingIndices = toRemove,
            queueSize = list.size,
            currentIndex = currentMediaItemIndex,
            supportsRangeMutations = !isJukeboxEnabled
        )
        if (plan is QueueRemovalPlan.None) return

        // The listener's own timeline walk is suppressed for the whole batch and done once at the
        // end (see withTimelinePublishSuppressed).
        withTimelinePublishSuppressedSync { applyQueueRemoval(plan, list) }
    }

    /**
     * After a rebuild with Shuffle on: the survivors keep the relative play order they had, on the
     * rebuilt queue (the position of a survivor is its rank among the survivors).
     */
    private fun restoreSurvivorShuffleOrder(
        plan: QueueRemovalPlan.RebuildAroundCurrent,
        queue: List<MediaItem>,
        orderBefore: IntArray
    ) {
        val survivors = plan.keepBefore + plan.current + plan.keepAfter
        val kept = survivors.toHashSet()
        val removed = (0 until queue.size).filterTo(HashSet()) { it !in kept }
        val order = survivingShuffleOrder(orderBefore, removed, queue.size)
        if (order.size != survivors.size) return
        RxBus.shufflePlayPublisher.onNext(
            RxBus.ShufflePlay(
                enabled = true,
                order = order,
                orderFingerprint = queueFingerprint(survivors.map { queue[it].mediaId })
            )
        )
    }

    private fun applyQueueRemoval(plan: QueueRemovalPlan, queue: List<MediaItem>) {
        val c = controller ?: return
        when (plan) {
            is QueueRemovalPlan.None -> Unit

            is QueueRemovalPlan.Ranges -> {
                Timber.i("Removing %d queue ranges", plan.ranges.size)
                // Back to front, so the indices of the ranges still to go stay valid.
                for (range in plan.ranges.asReversed()) {
                    c.removeMediaItems(range.first, range.last + 1)
                }
            }

            is QueueRemovalPlan.RebuildAroundCurrent -> {
                Timber.i(
                    "Rebuilding the queue around the current item (%d kept before, %d after)",
                    plan.keepBefore.size,
                    plan.keepAfter.size
                )
                val before = plan.keepBefore.map { queue[it] }
                val after = plan.keepAfter.map { queue[it] }
                // With Shuffle on, the items put back would each get a new random place in the play
                // order: take the order the survivors have now, to give it back below.
                val shuffleBefore = if (isShufflePlayEnabled) c.currentTimeline.shuffledWindowOrder() else null
                // The current item is never touched, so its source, buffer and position survive.
                c.removeMediaItems(plan.current + 1, queue.size)
                c.removeMediaItems(0, plan.current)
                if (before.isNotEmpty()) c.addMediaItems(0, before)
                if (after.isNotEmpty()) c.addMediaItems(before.size + 1, after)
                if (shuffleBefore != null) restoreSurvivorShuffleOrder(plan, queue, shuffleBefore)
            }

            is QueueRemovalPlan.Individually -> {
                var removed = 0
                for (index in plan.ascendingIndices) {
                    c.removeMediaItem(index - removed)
                    removed++
                }
            }
        }
    }

    @Synchronized
    fun removeFromPlaylist(position: Int) {
        controller?.removeMediaItem(position)
    }

    @Synchronized
    private fun serializeCurrentSession() {
        // Don't serialize invalid sessions
        if (currentMediaItemIndex == -1) return
        // The saved checkpoint is being restored: don't overwrite it with the not-yet-seeked player
        if (restoringSession) return

        val shuffle = currentShuffleOrder()
        playbackStateSerializer.serializeAsync(
            songs = playlist.map { it.toTrack() },
            currentPlayingIndex = currentMediaItemIndex,
            currentPlayingPosition = playerPosition,
            shufflePlay = isShufflePlayEnabled,
            repeatMode = repeatMode,
            shuffleOrder = shuffle?.first,
            shuffleOrderFingerprint = shuffle?.second
        )
    }

    @Synchronized
    private fun serializeCurrentPositionCheckpoint() {
        if (currentMediaItemIndex == -1 || restoringSession) return
        playbackStateSerializer.serializeCheckpointAsync(
            currentPlayingIndex = currentMediaItemIndex,
            currentPlayingPosition = playerPosition,
            shufflePlay = isShufflePlayEnabled,
            repeatMode = repeatMode
        )
    }

    /**
     * Issue #17, FIX B - defensive backstop for a silent decoder stall (hi-res FLAC on the
     * platform FLAC decoder stops emitting samples with no onPlayerError). Feeds a snapshot of
     * the player to [stallWatchdog] once per checkpoint tick and runs whatever it asks for:
     * one in-place recovery seek on first detection, then an actionable toast + skip/stop if the
     * next tick is still frozen. Healthy playback never produces an action, so normal behavior
     * is unchanged.
     */
    @Synchronized
    private fun checkForPlaybackStall() {
        val c = controller ?: return
        val state = c.playbackState
        val duration = c.duration.takeIf { it != C.TIME_UNSET }

        val action = stallWatchdog.onTick(
            positionMs = c.currentPosition,
            playWhenReady = c.playWhenReady,
            isReadyOrBuffering = state == Player.STATE_READY || state == Player.STATE_BUFFERING,
            // Transient audio-focus loss keeps playWhenReady true but freezes the position
            // (issue #34); Media3 reports it here, and it is not a decoder stall.
            playbackSuppressed = c.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            bufferedPositionMs = c.bufferedPosition,
            durationMs = duration
        )

        when (action) {
            is StallAction.None -> Unit

            is StallAction.Recover -> {
                val track = c.currentMediaItem?.toTrack()
                Timber.w(
                    "Playback stall detected at %d ms (track '%s', %d ms buffered ahead); " +
                        "nudging to %d ms and re-preparing",
                    c.currentPosition,
                    track?.title ?: track?.id ?: "?",
                    c.bufferedPosition - c.currentPosition,
                    action.seekTargetMs
                )
                ignoreNextSeekDiscontinuityForWatchdog = true
                c.seekTo(action.seekTargetMs)
                c.prepare()
            }

            is StallAction.Escalate -> {
                val hasNext = c.hasNextMediaItem()
                Timber.e(
                    "Playback still stalled at %d ms after recovery attempt; %s",
                    c.currentPosition,
                    if (hasNext) "skipping to next track" else "stopping"
                )
                val messageId = if (hasNext) {
                    R.string.download_play_error_stalled_skipped
                } else {
                    R.string.download_play_error_stalled_stopped
                }
                mainScope.launch {
                    toast(messageId, false, UApp.applicationContext())
                }
                if (hasNext) c.seekToNext() else c.stop()
            }
        }
    }

    @Synchronized
    fun serializeCurrentSessionSync() {
        if (!playbackStateSerializer.isReady || currentMediaItemIndex == -1) return

        val shuffle = currentShuffleOrder()
        playbackStateSerializer.serializeNow(
            tracks = playlist.map { it.toTrack() },
            currentPlayingIndex = currentMediaItemIndex,
            currentPlayingPosition = playerPosition,
            shufflePlay = isShufflePlayEnabled,
            repeatMode = repeatMode,
            shuffleOrder = shuffle?.first,
            shuffleOrderFingerprint = shuffle?.second
        )
    }

    /**
     * The play order of the queue the player holds now (queue positions in the order they play) and the
     * fingerprint of that queue, while Shuffle is on; null otherwise. Saved with the queue so that a
     * restored session plays in the order it was saved in.
     */
    private fun currentShuffleOrder(): Pair<IntArray, Long>? {
        if (!isShufflePlayEnabled) return null
        val timeline = controller?.currentTimeline ?: return null
        val order = timeline.shuffledWindowOrder() ?: return null
        return order to queueFingerprint(timeline.windowMediaIds())
    }

    @Synchronized
    fun seekToPrevious() {
        controller?.seekToPrevious()
    }

    @Synchronized
    fun canSeekToPrevious(): Boolean =
        controller?.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) == true

    @Synchronized
    fun seekToNext() {
        controller?.seekToNext()
    }

    @Synchronized
    fun canSeekToNext(): Boolean =
        controller?.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) == true

    @Synchronized
    fun reset() {
        controller?.clearMediaItems()
    }

    @get:Synchronized
    val playerPosition: Int
        get() {
            return controller?.currentPosition?.toInt() ?: 0
        }

    @get:Synchronized
    val playerDuration: Int
        get() {
            // Media3 will only report a duration when the file is prepared
            val reportedDuration = controller?.duration ?: C.TIME_UNSET
            if (reportedDuration != C.TIME_UNSET) return reportedDuration.toInt()
            // If Media3 doesn't know the duration yet, use the duration in the metadata
            return (currentMediaItem?.mediaMetadata?.extras?.getInt("duration") ?: 0) * 1000
        }

    val playbackState: Int
        get() = controller?.playbackState ?: 0

    /** True while Media3 holds an unrecovered playback error (IDLE + error, see #30/#32). */
    val hasPlaybackError: Boolean
        get() = controller?.playerError != null

    val isPlaying: Boolean
        get() = controller?.isPlaying ?: false

    @set:Synchronized
    var isJukeboxEnabled: Boolean
        get() = PlaybackService.actualBackend == PlayerBackend.JUKEBOX
        set(shouldEnable) {
            if (shouldEnable) {
                switchToJukebox()
            } else {
                switchToLocalPlayer()
            }
        }

    private fun switchToJukebox() {
        if (isJukeboxEnabled) return
        scheduleSwitchTo(PlayerBackend.JUKEBOX)
        DownloadService.requestStop()
        controller?.pause()
        controller?.stop()
    }

    private fun switchToLocalPlayer() {
        if (!isJukeboxEnabled) return
        scheduleSwitchTo(PlayerBackend.LOCAL)
        controller?.stop()
    }

    private fun scheduleSwitchTo(newBackend: PlayerBackend) {
        val currentPlaylist = playlist.toList()
        val currentIndex = controller?.currentMediaItemIndex ?: 0
        val currentPosition = controller?.currentPosition ?: 0

        Handler(Looper.getMainLooper()).postDelayed({
            // Change the backend
            PlaybackService.setBackend(newBackend)
            // Restore the media items
            controller?.setMediaItems(currentPlaylist, currentIndex, currentPosition)
        }, CONTROLLER_SWITCH_DELAY)
    }

    private fun releaseController() {
        // Set before release() so the resulting onDisconnected callback doesn't trigger a rebuild.
        isReleasingController = true
        controller?.removeListener(listeners)
        controller?.release()
        if (mediaControllerFuture != null) MediaController.releaseFuture(mediaControllerFuture!!)
        Timber.i("MediaPlayerController released")
    }

    fun adjustVolume(up: Boolean) {
        val delta = if (up) VOLUME_DELTA else -VOLUME_DELTA
        var gain = controller?.volume ?: return
        gain += delta
        gain = gain.coerceAtLeast(0.0f)
        gain = gain.coerceAtMost(1.0f)
        controller?.volume = gain
    }

    /*
     * Sets the rating of the current track
     */
    private fun setRating(rating: Rating) {
        if (controller is MediaController) {
            (controller as MediaController).setRating(rating)
        }
    }

    /*
     * This legacy function simply emits a rating update,
     * which will then be processed by both the RatingManager as well as the controller
     */
    fun legacyToggleStar() {
        if (currentMediaItem == null) return
        val track = currentMediaItem!!.toTrack()
        track.starred = !track.starred
        val rating = HeartRating(track.starred)

        RxBus.ratingSubmitter.onNext(
            RatingUpdate(
                track.id,
                rating
            )
        )
    }

    /*
     * This legacy function simply emits a rating update,
     * which will then be processed by both the RatingManager as well as the controller
     */
    fun legacySetRating(num: Int) {
        if (currentMediaItem == null) return
        val track = currentMediaItem!!.toTrack()
        track.userRating = num
        val rating = StarRating(5, num.toFloat())

        RxBus.ratingSubmitter.onNext(
            RatingUpdate(
                track.id,
                rating
            )
        )
    }

    val currentMediaItem: MediaItem?
        get() = controller?.currentMediaItem

    val currentMediaItemIndex: Int
        get() = controller?.currentMediaItemIndex ?: -1

    private fun getCurrentShuffleIndex(): Int {
        val currentMediaItemIndex = controller?.currentMediaItemIndex ?: return -1
        return getShuffledIndexOf(currentMediaItemIndex)
    }

    /**
     * Loops over the timeline windows to find the entry which matches the given closure.
     *
     * @param returnWindow Determines which of the two indexes of a match to return:
     * True for the position in the playlist, False for position in the play order.
     * @param searchClosure Determines the condition which the searched for window needs to match.
     * @return the index of the window that satisfies the search condition,
     * or [C.INDEX_UNSET] if not found.
     */
    @Suppress("KotlinConstantConditions")
    private fun getWindowIndexWhere(
        returnWindow: Boolean,
        searchClosure: (Int, Int) -> Boolean
    ): Int {
        val timeline = controller?.currentTimeline!!
        var windowIndex = timeline.getFirstWindowIndex(true)
        var count = 0

        while (windowIndex != C.INDEX_UNSET) {
            val match = searchClosure(count, windowIndex)
            if (match && returnWindow) return windowIndex
            if (match && !returnWindow) return count
            count++
            windowIndex = timeline.getNextWindowIndex(
                windowIndex,
                REPEAT_MODE_OFF,
                true
            )
        }

        return C.INDEX_UNSET
    }

    /**
     * Returns the index of the shuffled position of the current playback item given its original
     * position in the unshuffled timeline.
     *
     * @param searchPosition The index of the item in the unshuffled timeline to search for
     * in the shuffled timeline.
     * @return The index of the item in the shuffled timeline, or [C.INDEX_UNSET] if not found.
     */
    private fun getShuffledIndexOf(searchPosition: Int): Int =
        getWindowIndexWhere(false) { _, windowIndex ->
            windowIndex == searchPosition
        }

    /**
     * Returns the index of the unshuffled position of the current playback item given its shuffled
     * position in the shuffled timeline.
     *
     * @param shufflePosition the index of the item in the shuffled timeline to search for in the
     * unshuffled timeline.
     * @return the index of the item in the unshuffled timeline, or [C.INDEX_UNSET] if not found.
     */
    fun getUnshuffledIndexOf(shufflePosition: Int): Int = getWindowIndexWhere(true) { count, _ ->
        count == shufflePosition
    }

    val mediaItemCount: Int
        get() = controller?.mediaItemCount ?: 0

    fun getMediaItemAt(index: Int): MediaItem? = controller?.getMediaItemAt(index)

    val playlistSize: Int
        get() = controller?.currentTimeline?.windowCount ?: 0

    val playlist: List<MediaItem>
        get() {
            return Util.getPlayListFromTimeline(controller?.currentTimeline, false)
        }

    val playlistInPlayOrder: List<MediaItem>
        get() {
            return Util.getPlayListFromTimeline(
                controller?.currentTimeline,
                controller?.shuffleModeEnabled ?: false
            )
        }

    val playListDuration: Long
        get() = playlist.fold(0) { i, file ->
            i + (file.mediaMetadata.extras?.getInt("duration") ?: 0)
        }

    init {
        Timber.i("MediaPlayerController instance initiated")
    }

    enum class InsertionMode {
        CLEAR,
        APPEND,
        AFTER_CURRENT
    }

    enum class PlayerBackend { JUKEBOX, LOCAL }
}

/**
 * Positions in the queue to drop when leaving a server (see
 * [MediaPlayerManager.removeIncompleteTracksFromPlaylist]): every item whose [downloaded] flag
 * is `false`, **except** the one at [currentIndex] - that item is already playing from an open
 * Media3 source/buffer and must not be interrupted by the mode switch (issue #2). A
 * [currentIndex] of -1 (nothing playing) or one out of range keeps nothing back.
 *
 * The returned indices are ascending, so a caller removing them in order only has to offset by
 * the count already removed.
 */
internal fun incompleteTrackIndicesToRemove(
    downloaded: List<Boolean>,
    currentIndex: Int
): List<Int> = downloaded.indices.filter { index ->
    index != currentIndex && !downloaded[index]
}

/**
 * Whether a timeline update leaves the queue that was last published as it is, so that publishing it
 * again (which converts every item) can be skipped.
 *
 * Media3 reports a timeline change as [Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED] when items are
 * added, removed, moved or replaced, and as [Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE] when only
 * what the player knows about the existing items changed (e.g. a duration becomes known when the next
 * track is prepared). On a Pixel 7, 262 of 262 source updates in normal playback left the items
 * identical (docs/technical/TAKI_QUEUE_SCALABILITY.md).
 *
 * The reason alone is not trusted. The update is only redundant when it is a source update **and**
 * the timeline holds exactly the published queue: the same number of items with the same ids in the
 * same order. Anything else (a playlist change, nothing published yet, a different order, a different
 * id) is published as before. This allocates nothing but one [Timeline.Window].
 */
internal fun isRedundantSourceUpdate(timeline: Timeline, reason: Int, published: List<Track>?): Boolean {
    if (reason != Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE || published == null) return false
    val count = timeline.windowCount
    if (count != published.size) return false
    val window = Timeline.Window()
    for (index in 0 until count) {
        if (timeline.getWindow(index, window).mediaItem.mediaId != published[index].id) return false
    }
    return true
}

/**
 * How a set of queue positions is taken out of the player. Every mutation makes Media3 publish
 * the whole queue again, so the plan is the one with the fewest mutations that still leaves
 * playback exactly as it was.
 */
internal sealed interface QueueRemovalPlan {
    object None : QueueRemovalPlan

    /** One `removeMediaItems()` per run of adjacent positions. Order and shuffle order are kept. */
    data class Ranges(val ranges: List<kotlin.ranges.IntRange>) : QueueRemovalPlan

    /**
     * Four mutations for any pattern: remove everything after and before the item at [current],
     * then put the survivors ([keepBefore] / [keepAfter], original positions) back around it.
     */
    data class RebuildAroundCurrent(
        val current: Int,
        val keepBefore: List<Int>,
        val keepAfter: List<Int>
    ) : QueueRemovalPlan

    /** One `removeMediaItem()` per position: only for a player that has no range removal. */
    data class Individually(val ascendingIndices: List<Int>) : QueueRemovalPlan
}

/**
 * Chooses the [QueueRemovalPlan] for [ascendingIndices] (positions to remove, ascending) in a
 * queue of [queueSize] items.
 *
 * - Ranges are the default: they change nothing but the removed items.
 * - Rebuilding around the current item is used only when it needs fewer mutations than the
 *   ranges would ([MAX_RANGE_REMOVALS]) **and** it is known to be equivalent: the current item
 *   must exist and survive (it is the anchor that keeps playing). With Shuffle on the re-inserted
 *   items would get a new random place in the play order, so the caller gives the survivors'
 *   play order back afterwards (see ShuffleOrderSupport.kt); a range removal per run of removed
 *   items, each republishing the whole queue, took 6 s for 250 runs in a 500-track queue.
 * - A player without range removal (Jukebox) keeps removing one by one.
 */
internal fun planQueueRemoval(
    ascendingIndices: List<Int>,
    queueSize: Int,
    currentIndex: Int,
    supportsRangeMutations: Boolean
): QueueRemovalPlan {
    if (ascendingIndices.isEmpty()) return QueueRemovalPlan.None
    if (!supportsRangeMutations) return QueueRemovalPlan.Individually(ascendingIndices)

    val ranges = contiguousRanges(ascendingIndices)
    if (ranges.size <= MAX_RANGE_REMOVALS) return QueueRemovalPlan.Ranges(ranges)

    val removed = ascendingIndices.toSet()
    val currentSurvives = currentIndex in 0 until queueSize && currentIndex !in removed
    if (!currentSurvives) return QueueRemovalPlan.Ranges(ranges)

    return QueueRemovalPlan.RebuildAroundCurrent(
        current = currentIndex,
        keepBefore = (0 until currentIndex).filter { it !in removed },
        keepAfter = (currentIndex + 1 until queueSize).filter { it !in removed }
    )
}

/** Runs of adjacent positions in [ascendingIndices]: `[0, 1, 2, 5, 7, 8]` gives `0..2, 5..5, 7..8`. */
internal fun contiguousRanges(ascendingIndices: List<Int>): List<kotlin.ranges.IntRange> {
    val ranges = mutableListOf<kotlin.ranges.IntRange>()
    var start = -1
    var previous = -1
    for (index in ascendingIndices) {
        if (start == -1) {
            start = index
        } else if (index != previous + 1) {
            ranges.add(start..previous)
            start = index
        }
        previous = index
    }
    if (start != -1) ranges.add(start..previous)
    return ranges
}

/**
 * The index a queue-replacing request can hand to the player together with its items
 * (`setMediaItems(items, index, position)`), or null when the queue has to be loaded first and
 * started afterwards.
 *
 * Replacing atomically is possible when the request itself says where playback starts: a given
 * [startIndex], or a plain Play (which starts at the top). It is not when
 * - the request appends ([insertionMode] is not CLEAR);
 * - it is a whole-queue Shuffle with no start index: the first track is only known once
 *   PlaybackService has built the shuffle order over the loaded queue, and nothing may sound
 *   before that;
 * - it only loads the queue ([autoPlay] false, no start index): nothing may start at all;
 * - the Jukebox backend is active: its `setMediaItems()` issues a remote skip, which starts
 *   playback on the server.
 */
@Suppress("LongParameterList")
internal fun atomicQueueStartIndex(
    insertionMode: MediaPlayerManager.InsertionMode,
    startIndex: Int?,
    autoPlay: Boolean,
    shuffle: Boolean,
    jukebox: Boolean,
    queueSize: Int
): Int? {
    if (insertionMode != MediaPlayerManager.InsertionMode.CLEAR || jukebox) return null
    val start = startIndex ?: if (autoPlay && !shuffle) 0 else return null
    return start.takeIf { it in 0 until queueSize }
}

/**
 * Manual queue reordering moves playlist (unshuffled) indices, so it is only well-defined while
 * Shuffle is off (#29).
 */
fun isQueueReorderAllowed(shuffleEnabled: Boolean): Boolean = !shuffleEnabled
