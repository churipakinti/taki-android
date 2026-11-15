/*
 * QueueScalabilityCharacterizationTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.content.Context
import android.os.Environment
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.mockito.kotlin.mock
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.service.MediaPlayerManager.InsertionMode
import org.moire.ultrasonic.util.FileUtil
import org.moire.ultrasonic.util.MediaItemConverter
import org.moire.ultrasonic.util.buildMediaItem
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Queue scalability, step 1 - the deterministic half of the baseline (the timings come from the
 * device harness in `:queue-benchmark`).
 *
 * Two kinds of test live here:
 *  - **Characterization** of what the 100-track limit does today, so the limit cannot change by
 *    accident before the playback work that replaces it. These pin current behavior, including the
 *    parts that are known to be wrong for the user (see each test).
 *  - **Mutation counts**: how many timeline changes each way of removing tracks produces. Every
 *    timeline change makes Media3 re-publish the whole queue, so this count - not the queue size -
 *    is what turns a large queue into a main-thread stall. The range-based and constant-mutation
 *    strategies are defined in this file only; production code is unchanged.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class QueueScalabilityCharacterizationTest {

    private lateinit var manager: MediaPlayerManager
    private lateinit var player: FakeMedia3Player
    private var timelineChanges = 0
    private var startedKoin = false

    // The converter cache holds its entries weakly; keep them alive for the whole test.
    private val seededItems = mutableListOf<MediaItem>()

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
        FileUtil.cachedUltrasonicDirectory = File(
            Environment.getExternalStorageDirectory(),
            "Android/data/org.moire.ultrasonic.test"
        )
        if (GlobalContext.getOrNull() == null) {
            startKoin {
                modules(module { single<Context> { ApplicationProvider.getApplicationContext() } })
            }
            startedKoin = true
        }

        manager = MediaPlayerManager(mock(), mock())
        player = FakeMedia3Player(Looper.getMainLooper())
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                timelineChanges++
            }
        })
        manager.setPrivateField("controller", player)
    }

    @After
    fun tearDown() {
        if (startedKoin) {
            stopKoin()
            startedKoin = false
        }
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
        seededItems.clear()
    }

    // --- Characterization: the limit as it is today ---------------------------------------------

    @Test
    fun `Play on an oversized list still loads exactly MAX_QUEUE_SIZE tracks`() {
        for (size in listOf(500, 5_000)) {
            val tracks = tracks(size)
            manager.addToPlaylist(
                songs = tracks,
                autoPlay = true,
                shuffle = false,
                insertionMode = InsertionMode.CLEAR
            )
            pumpUntil { player.mediaItemCount == MAX_QUEUE_SIZE }

            assertEquals("queue size for a $size-track list", MAX_QUEUE_SIZE, player.mediaItemCount)
            assertEquals(
                "with no start index the window is the head of the list",
                tracks.take(MAX_QUEUE_SIZE).map { it.id },
                playerIds()
            )
        }
    }

    @Test
    fun `a start index deep in an oversized list keeps a window around it`() {
        val tracks = tracks(5_000)
        manager.addToPlaylist(
            songs = tracks,
            autoPlay = false,
            shuffle = false,
            insertionMode = InsertionMode.CLEAR,
            startIndex = 3_000
        )
        pumpUntil { player.mediaItemCount == MAX_QUEUE_SIZE && player.currentMediaItem != null }

        assertEquals(MAX_QUEUE_SIZE, player.mediaItemCount)
        assertEquals("the tapped track is the current one", tracks[3_000].id, player.currentMediaItem!!.mediaId)
    }

    /**
     * Known defect, pinned so the fix is a deliberate change: the list is cut to its first 100
     * tracks *before* it is shuffled, so Shuffle on a long playlist never reaches the rest.
     */
    @Test
    fun `Shuffle on an oversized list only ever draws from its first MAX_QUEUE_SIZE tracks`() {
        val tracks = tracks(5_000)
        manager.addToPlaylist(
            songs = tracks,
            autoPlay = true,
            shuffle = true,
            insertionMode = InsertionMode.CLEAR
        )
        pumpUntil { player.mediaItemCount == MAX_QUEUE_SIZE }

        val head = tracks.take(MAX_QUEUE_SIZE).map { it.id }.toSet()
        assertEquals(MAX_QUEUE_SIZE, player.mediaItemCount)
        assertTrue("every queued track comes from the head of the list", playerIds().all { it in head })
    }

    /** The limit does not hold for appends: the queue grows past it. Pinned for the same reason. */
    @Test
    fun `appending to a full queue exceeds MAX_QUEUE_SIZE`() {
        val tracks = tracks(200)
        manager.addToPlaylist(tracks.take(100), autoPlay = false, shuffle = false, insertionMode = InsertionMode.CLEAR)
        pumpUntil { player.mediaItemCount == 100 }
        manager.addToPlaylist(tracks.drop(100), autoPlay = false, shuffle = false, insertionMode = InsertionMode.APPEND)
        pumpUntil { player.mediaItemCount == 200 }

        assertEquals(200, player.mediaItemCount)
    }

    @Test
    fun `a persisted queue is trimmed to MAX_QUEUE_SIZE around the current track`() {
        val tracks = tracks(500, seedConverter = false)
        val serializer = PlaybackStateSerializer()
        serializer.serializeNow(
            tracks = tracks,
            currentPlayingIndex = 400,
            currentPlayingPosition = 12_000,
            shufflePlay = false,
            repeatMode = Player.REPEAT_MODE_OFF
        )

        val restored = serializer.deserializeNow()!!

        assertEquals(MAX_QUEUE_SIZE, restored.songs.size)
        assertEquals("the current track survives the trim", tracks[400].id, restored.songs[restored.currentPlayingIndex].id)
    }

    // --- Mutation counts: individual vs range-based vs constant ----------------------------------

    @Test
    fun `removing every track but the current one - timeline changes per strategy`() {
        for (size in listOf(100, 500)) {
            val downloaded = List(size) { false }
            val current = size / 2
            val toRemove = incompleteTrackIndicesToRemove(downloaded, current)

            loadDirectly(size, current)
            removeIndividually(toRemove)
            assertEquals("individual removals at $size", size - 1, timelineChanges)
            val expected = playerIds()

            loadDirectly(size, current)
            removeByRanges(toRemove)
            assertEquals("range removals at $size", 2, timelineChanges)
            assertEquals("both strategies leave the same queue", expected, playerIds())
        }
    }

    @Test
    fun `range removal of every track but the current one stays at two timeline changes at any size`() {
        for (size in listOf(5_000, 10_000)) {
            val current = size / 2
            val toRemove = incompleteTrackIndicesToRemove(List(size) { false }, current)

            loadDirectly(size, current)
            removeByRanges(toRemove)

            assertEquals(2, timelineChanges)
            assertEquals(1, player.mediaItemCount)
            assertEquals(itemId(current), player.currentMediaItem!!.mediaId)
        }
    }

    /**
     * The worst case for ranges: downloaded and streamed tracks alternate, so every range is one
     * item long. Rebuilding around the current item needs four mutations whatever the pattern.
     */
    @Test
    fun `a scattered keep-set - ranges degrade to one change per item, rebuilding stays at four`() {
        val size = 500
        val current = size / 2
        val downloaded = List(size) { it % 2 == 0 }
        val toRemove = incompleteTrackIndicesToRemove(downloaded, current)

        loadDirectly(size, current)
        removeIndividually(toRemove)
        val individual = timelineChanges
        val expected = playerIds()

        loadDirectly(size, current)
        removeByRanges(toRemove)
        val ranges = timelineChanges
        assertEquals(expected, playerIds())

        loadDirectly(size, current)
        rebuildAroundCurrent(toRemove.toSet(), current)
        val rebuilt = timelineChanges
        assertEquals(expected, playerIds())
        // That the playing item stays current (and keeps playing) through the four mutations is
        // checked on a real ExoPlayer by the device harness: FakeMedia3Player does not shift its
        // current index when items are inserted before it.

        assertEquals(toRemove.size, individual)
        assertEquals("no two removed items are adjacent here", toRemove.size, ranges)
        assertEquals(4, rebuilt)
    }

    // --- Candidate strategies (test-only; production still removes one by one) --------------------

    /** What MediaPlayerManager.removeIncompleteTracksFromPlaylist() does today. */
    private fun removeIndividually(ascendingIndices: List<Int>) {
        var removed = 0
        for (index in ascendingIndices) {
            player.removeMediaItem(index - removed)
            removed++
        }
        idle()
    }

    /** One removeMediaItems() per run of adjacent indices, back to front so indices stay valid. */
    private fun removeByRanges(ascendingIndices: List<Int>) {
        for (range in contiguousRanges(ascendingIndices).asReversed()) {
            player.removeMediaItems(range.first, range.last + 1)
        }
        idle()
    }

    /** Drop both sides of the current item, then put the survivors back: always four mutations. */
    private fun rebuildAroundCurrent(remove: Set<Int>, current: Int) {
        val count = player.mediaItemCount
        val keepBefore = (0 until current).filter { it !in remove }.map { player.getMediaItemAt(it) }
        val keepAfter = (current + 1 until count).filter { it !in remove }.map { player.getMediaItemAt(it) }
        player.removeMediaItems(current + 1, count)
        player.removeMediaItems(0, current)
        player.addMediaItems(0, keepBefore)
        player.addMediaItems(keepAfter)
        idle()
    }

    private fun contiguousRanges(ascendingIndices: List<Int>): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var start = -1
        var previous = -1
        for (index in ascendingIndices) {
            if (start == -1) {
                start = index
            } else if (index != previous + 1) {
                ranges += start..previous
                start = index
            }
            previous = index
        }
        if (start != -1) ranges += start..previous
        return ranges
    }

    // --- Helpers ----------------------------------------------------------------------------------

    /** Puts [size] items straight into the player (no cap) and resets the change counter. */
    private fun loadDirectly(size: Int, current: Int) {
        player.setMediaItems(
            List(size) { buildMediaItem(title = "Song $it", mediaId = itemId(it), isPlayable = true) },
            current,
            0L
        )
        idle()
        timelineChanges = 0
    }

    private fun itemId(index: Int) = "t$index"

    private fun tracks(size: Int, seedConverter: Boolean = true): List<Track> = List(size) { i ->
        Track(id = itemId(i), title = "Song $i", artist = "Artist", album = "Album", isDirectory = false)
    }.also { tracks ->
        if (!seedConverter) return@also
        // Make Track.toMediaItem() a pure cache hit so it never reaches FileUtil/Settings
        // (unloadable in this module's resource-less unit-test setup).
        tracks.forEach { track ->
            val item = buildMediaItem(title = track.title!!, mediaId = track.id, isPlayable = true)
            seededItems += item
            MediaItemConverter.addToCache(track.id, item)
        }
    }

    private fun playerIds(): List<String> =
        (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pumpUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (condition()) return
            Thread.sleep(5)
        }
        idle()
    }
}
