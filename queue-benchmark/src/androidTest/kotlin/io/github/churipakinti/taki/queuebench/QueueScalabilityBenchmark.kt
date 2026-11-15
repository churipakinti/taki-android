/*
 * QueueScalabilityBenchmark.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package io.github.churipakinti.taki.queuebench

import android.content.Context
import android.media.session.MediaController as PlatformMediaController
import android.media.session.MediaSession as PlatformMediaSession
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith
import org.moire.ultrasonic.domain.Track

/**
 * Measures what a large playback queue costs on a real device, and where the cost comes from.
 *
 * Every scenario runs against a private ExoPlayer and (depending on the configuration) a private
 * Media3 session created by this test: it never talks to Taki's PlaybackService and reads or
 * writes none of the app's data. Results go to logcat under the tag [TAG], one `QB|...` line per
 * measurement (see README.md).
 *
 * Instrumentation arguments:
 *  - `sizes`    comma separated queue sizes, default `100,500,5000,10000`
 *  - `configs`  comma separated [Config] names, default all
 *  - `budgetMs` time budget for one loop of individual removals, default `20000`
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class QueueScalabilityBenchmark {

    /** Where the queue lives and who is told about it. */
    enum class Config {
        /** ExoPlayer alone: the cost of the playback engine itself. */
        BARE,

        /** A session whose player hides COMMAND_GET_TIMELINE: session attached, queue never synced. */
        SESSION_NO_TIMELINE,

        /** A session with nobody connected: Media3 still publishes the queue to the platform session. */
        SESSION,

        /** [SESSION] plus a platform MediaController callback, the way Android Auto / Bluetooth observe. */
        SESSION_LEGACY_OBSERVER,

        /** [SESSION] plus an in-process Media3 MediaController that issues every mutation (Taki's path). */
        SESSION_CONTROLLER
    }

    /** How much metadata each item carries. */
    enum class Payload {
        /** The extras Taki's Track.toMediaItem() attaches today. */
        HEAVY,

        /** Title / artist / album only, no extras. */
        LIGHT
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val sessionCounter = AtomicInteger()
    private lateinit var audioUri: Uri

    @Test
    fun measure() {
        val args = InstrumentationRegistry.getArguments()
        val sizes = (args.getString("sizes") ?: "100,500,5000,10000")
            .split(',').map { it.trim().toInt() }
        val configs = args.getString("configs")
            ?.split(',')?.map { Config.valueOf(it.trim()) }
            ?: Config.values().toList()
        val budgetMs = (args.getString("budgetMs") ?: "20000").toLong()

        audioUri = Uri.fromFile(writeSilentWav())
        log("QB|n|config|payload|op|call_ms|settle_ms|ops|timeline_events|legacy_queue_callbacks|note")

        // Class loading and JIT warm-up, not recorded.
        runScenario(Config.BARE, WARM_UP_SIZE, Payload.HEAVY, budgetMs, record = false)
        runScenario(Config.SESSION_CONTROLLER, WARM_UP_SIZE, Payload.HEAVY, budgetMs, record = false)

        for (n in sizes) {
            for (config in configs) {
                runScenario(config, n, Payload.HEAVY, budgetMs, record = true)
            }
            if (Config.SESSION_LEGACY_OBSERVER in configs) {
                runScenario(Config.SESSION_LEGACY_OBSERVER, n, Payload.LIGHT, budgetMs, record = true)
            }
        }
        for (n in sizes) measurePersistence(n)
        log("QB|done")
    }

    // ---------------------------------------------------------------------------------------
    // One configuration at one size
    // ---------------------------------------------------------------------------------------

    @Suppress("LongMethod")
    private fun runScenario(config: Config, n: Int, payload: Payload, budgetMs: Long, record: Boolean) {
        val heapBefore = usedHeapKb()
        val items = buildItems(n, payload)
        val rig = Rig(config)
        val current = n / 2
        fun emit(op: String, timing: Timing, ops: Int = 1, note: String = "") {
            if (record) rig.emit(n, payload, op, timing, ops, note)
        }

        try {
            rig.setUp()

            // 1. Build in one call, positioned in the middle of the queue.
            rig.mark()
            var timing = rig.timed(expectedCount = n) { it.setMediaItems(items, current, 0L) }
            emit("build_single", timing)

            // What a legacy controller (Android Auto, Bluetooth) is handed, and how big it is.
            rig.platformController?.let { platform ->
                val legacy = rig.awaitLegacyQueue(n)
                emit("legacy_queue_delivered", Timing(0.0, legacy), note = "size=${rig.lastLegacyQueueSize}")
                val start = SystemClock.elapsedRealtimeNanos()
                val queue = platform.queue
                val fetchMs = (SystemClock.elapsedRealtimeNanos() - start) / NANOS_PER_MS
                emit(
                    "legacy_queue_fetch",
                    Timing(fetchMs, fetchMs),
                    note = "size=${queue?.size ?: -1};parcel_bytes=${parcelSize(queue)}"
                )
            }

            if (record) {
                val heapAfter = usedHeapKb()
                rig.emit(n, payload, "heap_delta_kb", Timing(0.0, 0.0), 1, "kb=${heapAfter - heapBefore}")
            }

            // 2. Prepare the current item (real, silent audio) and jump to the far end and back.
            rig.mark()
            timing = rig.timed(until = { it.playbackState == Player.STATE_READY }) { it.prepare() }
            emit("prepare_to_ready", timing)

            rig.mark()
            timing = rig.timed(
                until = { it.currentMediaItemIndex == n - 1 && it.playbackState == Player.STATE_READY }
            ) { it.seekTo(n - 1, 0L) }
            emit("seek_to_last_ready", timing)
            rig.timed(until = { it.currentMediaItemIndex == current }) { it.seekTo(current, 0L) }

            // 3. Range removal: everything except the current item, in two calls.
            rig.mark()
            timing = rig.timed(expectedCount = 1) {
                it.removeMediaItems(current + 1, n)
                it.removeMediaItems(0, current)
            }
            emit("remove_all_but_current_ranges", timing, ops = 2)

            // 4. Chunked build, the way MediaPlayerManager.addToPlaylistLocked() does it today.
            rig.timed(expectedCount = 0) { it.clearMediaItems() }
            rig.mark()
            var totalCall = 0.0
            var totalSettle = 0.0
            var maxSettle = 0.0
            var added = 0
            val chunks = items.chunked(CHUNK_SIZE)
            for (chunk in chunks) {
                added += chunk.size
                val t = rig.timed(expectedCount = added) { it.addMediaItems(chunk) }
                totalCall += t.callMs
                totalSettle += t.settleMs
                maxSettle = maxOf(maxSettle, t.settleMs)
            }
            emit(
                "build_chunked_$CHUNK_SIZE",
                Timing(totalCall, totalSettle),
                ops = chunks.size,
                note = "max_chunk_settle_ms=${fmt(maxSettle)}"
            )
            rig.timed(until = { it.currentMediaItemIndex == current }) { it.seekTo(current, 0L) }

            // 5. The historical scenario: remove every item except the current one, one by one
            //    (removeIncompleteTracksFromPlaylist()).
            //    Up to SINGLE_TURN_MAX_SIZE items this is the faithful reproduction: one loop, one
            //    main-thread turn, every item. Above that the loop is capped and split into short
            //    turns: issued in a single turn against 5,000 items it exhausts the heap (every
            //    removal leaves a full-size timeline waiting for the blocked main thread), and
            //    through a controller the session would be busy for minutes. `ops` says how many
            //    removals were really made, so the cost per removal stays comparable.
            rig.mark()
            val singleTurn = n <= SINGLE_TURN_MAX_SIZE
            val maxRemovals = if (singleTurn) n - 1 else minOf(n - 1, LARGE_QUEUE_REMOVAL_CAP)
            val turnSize = if (singleTurn) maxRemovals else REMOVALS_PER_TURN
            var done = 0
            totalCall = 0.0
            totalSettle = 0.0
            var maxCall = 0.0
            val deadline = SystemClock.elapsedRealtime() + budgetMs
            while (done < maxRemovals && SystemClock.elapsedRealtime() < deadline) {
                val batch = minOf(turnSize, maxRemovals - done)
                val alreadyRemoved = done
                val t = rig.timed(expectedCount = n - done - batch, settleTimeoutMs = LONG_SETTLE_TIMEOUT_MS) { player ->
                    // Same walk as the production loop: ascending original indices, skipping the
                    // current item, each shifted by what is already gone.
                    for (k in 0 until batch) {
                        val ordinal = alreadyRemoved + k
                        val originalIndex = if (ordinal < current) ordinal else ordinal + 1
                        player.removeMediaItem(originalIndex - ordinal)
                    }
                }
                done += batch
                totalCall += t.callMs
                totalSettle += t.settleMs
                maxCall = maxOf(maxCall, t.callMs)
            }
            emit(
                "remove_all_but_current_individually",
                Timing(totalCall, totalSettle),
                ops = done,
                note = (if (singleTurn) "single_turn" else "turns_of_$REMOVALS_PER_TURN") +
                    ";max_turn_call_ms=${fmt(maxCall)}" +
                    (if (done < n - 1) ";STOPPED;remaining=${n - 1 - done}" else ";left=${rig.count()}")
            )

            // 6. A scattered keep-set (every other item survives) done with a constant number of
            //    mutations: drop both sides of the current item, then re-add the survivors.
            rig.timed(expectedCount = 0) { it.clearMediaItems() }
            rig.timed(expectedCount = n, until = { it.playbackState == Player.STATE_READY }) {
                it.setMediaItems(items, current, 0L)
                it.prepare()
            }
            val keepBefore = items.subList(0, current).filterIndexed { i, _ -> i % 2 == 0 }
            val keepAfter = items.subList(current + 1, n).filterIndexed { i, _ -> i % 2 == 0 }
            rig.mark()
            timing = rig.timed(expectedCount = keepBefore.size + 1 + keepAfter.size) {
                it.removeMediaItems(current + 1, n)
                it.removeMediaItems(0, current)
                it.addMediaItems(0, keepBefore)
                it.addMediaItems(keepAfter)
            }
            var survivor = ""
            instrumentation.runOnMainSync {
                survivor = "current_kept=${rig.currentId() == items[current].mediaId};" +
                    "still_ready=${rig.playbackState() == Player.STATE_READY}"
            }
            emit("keep_every_other_in_4_mutations", timing, ops = 4, note = survivor)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.e(TAG, "Scenario $config n=$n failed", e)
            if (record) log("QB|$n|$config|$payload|FAILED|||||||${e.javaClass.simpleName}: ${e.message}")
        } finally {
            rig.tearDown()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Persistence: what PlaybackStateSerializer pays for a queue of this size
    // ---------------------------------------------------------------------------------------

    private fun measurePersistence(n: Int) {
        val tracks = ArrayList<Track>(n)
        for (i in 0 until n) tracks += syntheticTrack(i)
        val file = File(context.filesDir, "queue-bench-state.ser")
        val cursorFile = File(context.filesDir, "queue-bench-cursor.ser")

        val write = median { writeAtomically(file, SavedQueue(tracks, n / 2, 91_000, false, 0)) }
        val read = median {
            ObjectInputStream(BufferedInputStream(AtomicFile(file).openRead())).use { it.readObject() }
        }
        val signature = median {
            val builder = StringBuilder(tracks.size * 8 + 24)
            for (track in tracks) builder.append(track.id).append(',')
            builder.toString().length
        }
        val cursor = median { writeAtomically(cursorFile, SavedCursor(n / 2, 91_000, false, 0)) }

        log("QB|$n|PERSISTENCE|HEAVY|write_full_queue|${fmt(write)}|${fmt(write)}|1||||bytes=${file.length()}")
        log("QB|$n|PERSISTENCE|HEAVY|read_full_queue|${fmt(read)}|${fmt(read)}|1||||")
        log("QB|$n|PERSISTENCE|HEAVY|structural_signature|${fmt(signature)}|${fmt(signature)}|1||||")
        log("QB|$n|PERSISTENCE|HEAVY|write_cursor_only|${fmt(cursor)}|${fmt(cursor)}|1||||bytes=${cursorFile.length()}")
        file.delete()
        cursorFile.delete()
    }

    private fun writeAtomically(file: File, value: Serializable) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        ObjectOutputStream(BufferedOutputStream(stream)).apply {
            writeObject(value)
            flush()
        }
        atomic.finishWrite(stream)
    }

    private fun median(block: () -> Any?): Double {
        val samples = DoubleArray(PERSISTENCE_SAMPLES) {
            val start = SystemClock.elapsedRealtimeNanos()
            block()
            (SystemClock.elapsedRealtimeNanos() - start) / NANOS_PER_MS
        }
        samples.sort()
        return samples[samples.size / 2]
    }

    private data class SavedQueue(
        val songs: List<Track>,
        val index: Int,
        val position: Int,
        val shuffle: Boolean,
        val repeat: Int
    ) : Serializable

    private data class SavedCursor(
        val index: Int,
        val position: Int,
        val shuffle: Boolean,
        val repeat: Int
    ) : Serializable

    // ---------------------------------------------------------------------------------------
    // The player / session under test
    // ---------------------------------------------------------------------------------------

    private data class Timing(val callMs: Double, val settleMs: Double)

    private inner class Rig(private val config: Config) {
        private lateinit var exo: ExoPlayer
        private var session: MediaSession? = null
        private var controller: MediaController? = null
        private var observerThread: HandlerThread? = null
        private lateinit var mutator: Player

        var platformController: PlatformMediaController? = null
            private set

        private val timelineEvents = AtomicInteger()
        private val legacyQueueCallbacks = AtomicInteger()

        @Volatile var lastLegacyQueueSize = -1
            private set

        @Volatile private var lastLegacyQueueAt = 0L

        private var markedTimelineEvents = 0
        private var markedLegacyCallbacks = 0
        private var markedAt = 0L

        private val platformCallback = object : PlatformMediaController.Callback() {
            override fun onQueueChanged(queue: MutableList<PlatformMediaSession.QueueItem>?) {
                lastLegacyQueueSize = queue?.size ?: 0
                lastLegacyQueueAt = SystemClock.elapsedRealtime()
                legacyQueueCallbacks.incrementAndGet()
            }
        }

        fun setUp() {
            instrumentation.runOnMainSync {
                exo = ExoPlayer.Builder(context).build()
                exo.volume = 0f
                exo.addListener(object : Player.Listener {
                    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                        timelineEvents.incrementAndGet()
                    }
                })
                mutator = exo
                if (config != Config.BARE) {
                    val sessionPlayer: Player =
                        if (config == Config.SESSION_NO_TIMELINE) NoTimelinePlayer(exo) else exo
                    session = MediaSession.Builder(context, sessionPlayer)
                        .setId("queue-bench-${sessionCounter.incrementAndGet()}")
                        .setCallback(RestoreUriCallback())
                        .build()
                }
            }
            if (config == Config.SESSION_LEGACY_OBSERVER) {
                val thread = HandlerThread("queue-bench-legacy-observer").also { it.start() }
                observerThread = thread
                platformController = PlatformMediaController(context, session!!.platformToken).also {
                    it.registerCallback(platformCallback, Handler(thread.looper))
                }
            }
            if (config == Config.SESSION_CONTROLLER) {
                val connected = MediaController.Builder(context, session!!.token)
                    .setApplicationLooper(Looper.getMainLooper())
                    .buildAsync()
                    .get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                controller = connected
                mutator = connected
            }
            settle()
        }

        fun tearDown() {
            platformController?.unregisterCallback(platformCallback)
            instrumentation.runOnMainSync {
                controller?.release()
                session?.release()
                if (::exo.isInitialized) exo.release()
            }
            observerThread?.quitSafely()
            settle()
        }

        fun count(): Int {
            var count = 0
            instrumentation.runOnMainSync { count = exo.mediaItemCount }
            return count
        }

        /** Main thread only. */
        fun currentId(): String? = exo.currentMediaItem?.mediaId

        /** Main thread only. */
        fun playbackState(): Int = exo.playbackState

        /** Resets the per-operation counters. */
        fun mark() {
            markedTimelineEvents = timelineEvents.get()
            markedLegacyCallbacks = legacyQueueCallbacks.get()
            markedAt = SystemClock.elapsedRealtime()
        }

        /**
         * Runs [block] in one main-thread turn. `callMs` is how long that turn blocked the main
         * thread; `settleMs` runs until the main looper is idle again and the engine has reached
         * the expected state ([expectedCount] items, or [until]).
         */
        fun timed(
            expectedCount: Int? = null,
            settleTimeoutMs: Long = SETTLE_TIMEOUT_MS,
            until: ((Player) -> Boolean)? = null,
            block: (Player) -> Unit
        ): Timing {
            var callNanos = 0L
            val start = SystemClock.elapsedRealtimeNanos()
            instrumentation.runOnMainSync {
                val callStart = SystemClock.elapsedRealtimeNanos()
                block(mutator)
                callNanos = SystemClock.elapsedRealtimeNanos() - callStart
            }
            val deadline = SystemClock.elapsedRealtime() + settleTimeoutMs
            while (true) {
                var reached = false
                instrumentation.runOnMainSync {
                    reached = (expectedCount == null || exo.mediaItemCount == expectedCount) &&
                        (until == null || until(exo))
                }
                if (reached || SystemClock.elapsedRealtime() > deadline) break
                Thread.sleep(1)
            }
            settle()
            return Timing(
                callNanos / NANOS_PER_MS,
                (SystemClock.elapsedRealtimeNanos() - start) / NANOS_PER_MS
            )
        }

        /** Milliseconds from [mark] until the legacy observer has been handed a queue of [size]. */
        fun awaitLegacyQueue(size: Int): Double {
            val deadline = SystemClock.elapsedRealtime() + LEGACY_TIMEOUT_MS
            while (lastLegacyQueueSize != size && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(2)
            }
            return (lastLegacyQueueAt - markedAt).toDouble()
        }

        fun emit(n: Int, payload: Payload, op: String, timing: Timing, ops: Int, note: String) {
            // Give a legacy observer a moment to receive what the operation published.
            if (platformController != null) Thread.sleep(LEGACY_GRACE_MS)
            log(
                listOf(
                    "QB", n, config, payload, op,
                    fmt(timing.callMs), fmt(timing.settleMs), ops,
                    timelineEvents.get() - markedTimelineEvents,
                    legacyQueueCallbacks.get() - markedLegacyCallbacks,
                    note
                ).joinToString("|")
            )
        }
    }

    /** A session player that never exposes its timeline: Media3 then publishes no queue at all. */
    private class NoTimelinePlayer(player: Player) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon().remove(Player.COMMAND_GET_TIMELINE).build()

        override fun isCommandAvailable(command: Int): Boolean =
            command != Player.COMMAND_GET_TIMELINE && super.isCommandAvailable(command)
    }

    /** Items lose their playback URI on the way from a controller; restore it, as Taki does. */
    private class RestoreUriCallback : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
            mediaItems.mapTo(ArrayList(mediaItems.size)) { item ->
                item.buildUpon().setUri(item.requestMetadata.mediaUri).build()
            }
        )
    }

    // ---------------------------------------------------------------------------------------
    // Synthetic data
    // ---------------------------------------------------------------------------------------

    private fun buildItems(n: Int, payload: Payload): List<MediaItem> = List(n) { i ->
        val track = syntheticTrack(i)
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        if (payload == Payload.HEAVY) {
            // Same fields, in the same places, as Track.toMediaItem() in the app.
            metadata
                .setGenre(track.genre)
                .setArtworkUri(Uri.parse("content://io.github.churipakinti.taki.provider/${track.coverArt}"))
                .setUserRating(HeartRating(track.starred))
                .setTrackNumber(track.track)
                .setReleaseYear(track.year)
                .setDiscNumber(track.discNumber)
                .setExtras(
                    Bundle().apply {
                        putInt("serverId", track.serverId)
                        putString("parent", track.parent)
                        putString("albumId", track.albumId)
                        putString("artistId", track.artistId)
                        putString("contentType", track.contentType)
                        putString("suffix", track.suffix)
                        putString("transcodedContentType", track.transcodedContentType)
                        putString("transcodedSuffix", track.transcodedSuffix)
                        putString("coverArt", track.coverArt)
                        putLong("size", track.size!!)
                        putInt("duration", track.duration!!)
                        putInt("bitRate", track.bitRate!!)
                        putString("path", track.path)
                        putBoolean("isVideo", track.isVideo)
                        putBoolean("starred", track.starred)
                        putString("type", track.type)
                        putString("created", "Aug 13, 2026")
                        putInt("closeness", track.closeness)
                        putInt("bookmarkPosition", track.bookmarkPosition)
                        putString("name", track.name)
                    }
                )
        }
        MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(audioUri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(audioUri).build())
            .setMediaMetadata(metadata.build())
            .build()
    }

    /** Field lengths modelled on a Navidrome library (32-character ids, real-looking paths). */
    private fun syntheticTrack(i: Int): Track {
        val disc = i / TRACKS_PER_DISC + 1
        return Track(
            id = String.format(Locale.ROOT, "%032x", i.toLong() + ID_OFFSET),
            serverId = 1,
            parent = String.format(Locale.ROOT, "%032x", disc.toLong()),
            isDirectory = false,
            title = "Cantata BWV $i: Movement ${i % TRACKS_PER_DISC + 1} - Chorus and Recitative",
            album = "Bach 333: The New Complete Edition",
            albumId = String.format(Locale.ROOT, "%032x", ALBUM_ID),
            artist = "Johann Sebastian Bach; Bach Collegium Japan; Masaaki Suzuki",
            artistId = String.format(Locale.ROOT, "%032x", ARTIST_ID),
            track = i % TRACKS_PER_DISC + 1,
            year = 2018,
            genre = "Classical",
            contentType = "audio/flac",
            suffix = "flac",
            coverArt = String.format(Locale.ROOT, "mf-%032x_5f3c1a2b", i.toLong() + ID_OFFSET),
            size = 31_457_280L + i,
            duration = 240 + i % 300,
            bitRate = 921,
            path = "Johann Sebastian Bach/Bach 333 - The New Complete Edition/" +
                "CD$disc/${i % TRACKS_PER_DISC + 1} - Cantata BWV $i - Movement.flac",
            discNumber = disc,
            type = "music"
        )
    }

    /** One second of silence, so prepare() and seeks run against a real, decodable source. */
    private fun writeSilentWav(): File {
        val file = File(context.cacheDir, "queue-bench-silence.wav")
        val dataSize = WAV_SAMPLE_RATE * 2
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(WAV_HEADER_SIZE - 8 + dataSize); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(WAV_SAMPLE_RATE); putInt(WAV_SAMPLE_RATE * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(dataSize)
        }
        file.outputStream().use {
            it.write(header.array())
            it.write(ByteArray(dataSize))
        }
        return file
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    /** Waits until everything already queued on the main looper has run. */
    private fun settle() {
        repeat(SETTLE_PASSES) { instrumentation.runOnMainSync { } }
        instrumentation.waitForIdleSync()
    }

    private fun parcelSize(queue: List<PlatformMediaSession.QueueItem>?): Int {
        if (queue == null) return -1
        val parcel = Parcel.obtain()
        return try {
            parcel.writeTypedList(queue)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    private fun usedHeapKb(): Long {
        repeat(2) {
            Runtime.getRuntime().gc()
            System.runFinalization()
            Thread.sleep(GC_PAUSE_MS)
        }
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / BYTES_PER_KB
    }

    private fun fmt(value: Double): String = String.format(Locale.ROOT, "%.1f", value)

    private fun log(line: String) {
        Log.i(TAG, line)
        // Also reported through the instrumentation, so the run is readable without logcat.
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", line + "\n") })
    }

    private companion object {
        const val TAG = "QUEUEBENCH"
        const val WARM_UP_SIZE = 200
        const val CHUNK_SIZE = 200
        const val TRACKS_PER_DISC = 25
        const val ID_OFFSET = 0x5eed_0000L
        const val ALBUM_ID = 0xa1b0_0001L
        const val ARTIST_ID = 0xa271_0001L
        const val NANOS_PER_MS = 1_000_000.0
        const val BYTES_PER_KB = 1024
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val SETTLE_TIMEOUT_MS = 120_000L
        const val LONG_SETTLE_TIMEOUT_MS = 600_000L
        const val SINGLE_TURN_MAX_SIZE = 1_000
        const val LARGE_QUEUE_REMOVAL_CAP = 300
        const val REMOVALS_PER_TURN = 20
        const val LEGACY_TIMEOUT_MS = 20_000L
        const val LEGACY_GRACE_MS = 300L
        const val GC_PAUSE_MS = 150L
        const val SETTLE_PASSES = 3
        const val PERSISTENCE_SAMPLES = 5
        const val WAV_SAMPLE_RATE = 8_000
        const val WAV_HEADER_SIZE = 44
    }
}
