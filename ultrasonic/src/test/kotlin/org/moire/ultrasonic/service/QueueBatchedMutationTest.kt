/*
 * QueueBatchedMutationTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.service.MediaPlayerManager.InsertionMode
import org.moire.ultrasonic.util.MediaItemConverter
import org.moire.ultrasonic.util.buildMediaItem
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Queue scalability, step 2 - queue changes are made in as few player mutations as possible.
 *
 * Every timeline change makes Media3 publish the whole queue to the platform session again, so
 * the number of timeline changes an operation causes is what these tests count (through a
 * [Player.Listener] on a [FakeMedia3Player]), next to the playback state the operation must
 * leave untouched: order, current item, position, shuffle and repeat.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class QueueBatchedMutationTest {

    private lateinit var manager: MediaPlayerManager
    private lateinit var player: FakeMedia3Player
    private var timelineChanges = 0

    // The converter cache holds its entries weakly; keep them alive for the whole test.
    private val seededItems = mutableListOf<MediaItem>()

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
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
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
        seededItems.clear()
    }

    // --- Queue construction ----------------------------------------------------------------------

    @Test
    fun `Play builds the queue in one timeline change and starts at the top`() {
        val tracks = tracks(60)

        manager.addToPlaylist(tracks, autoPlay = true, shuffle = false, insertionMode = InsertionMode.CLEAR)
        pumpUntil { player.mediaItemCount == 60 && player.playWhenReady }

        assertEquals("timeline changes", 1, timelineChanges)
        assertEquals(tracks.map { it.id }, playerIds())
        assertEquals(0, player.currentMediaItemIndex)
        assertEquals(0L, player.currentPosition)
        assertTrue(player.playWhenReady)
        assertEquals(Player.STATE_READY, player.playbackState)
    }

    @Test
    fun `a tapped track starts at its own index with the queue built in one timeline change`() {
        val tracks = tracks(60)

        manager.addToPlaylist(
            tracks,
            autoPlay = false,
            shuffle = false,
            insertionMode = InsertionMode.CLEAR,
            startIndex = 37
        )
        pumpUntil { player.mediaItemCount == 60 && player.playWhenReady }

        assertEquals("timeline changes", 1, timelineChanges)
        assertEquals(37, player.currentMediaItemIndex)
        assertEquals(tracks[37].id, player.currentMediaItem!!.mediaId)
        assertEquals(0L, player.currentPosition)
        assertTrue("a tapped track plays even though autoPlay is false, as before", player.playWhenReady)
    }

    @Test
    fun `a start position is applied together with the queue`() {
        val tracks = tracks(10)
        var seeks = 0
        player.beforeSeek = { seeks++ }

        manager.addToPlaylist(
            tracks,
            autoPlay = true,
            shuffle = false,
            insertionMode = InsertionMode.CLEAR,
            startIndex = 4,
            startPositionMs = 91_000
        )
        pumpUntil { player.mediaItemCount == 10 && player.playWhenReady }

        assertEquals(4, player.currentMediaItemIndex)
        assertEquals(91_000L, player.currentPosition)
        assertEquals("the start is part of the queue replacement, not a later seek", 0, seeks)
        assertEquals(1, timelineChanges)
    }

    @Test
    fun `replacing a playing queue does not pass through an empty queue`() {
        manager.addToPlaylist(tracks(5, "a"), autoPlay = true, shuffle = false, insertionMode = InsertionMode.CLEAR)
        pumpUntil { player.mediaItemCount == 5 && player.playWhenReady }
        val sizes = mutableListOf<Int>()
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                sizes += timeline.windowCount
            }
        })
        val next = tracks(8, "b")

        manager.addToPlaylist(next, autoPlay = true, shuffle = false, insertionMode = InsertionMode.CLEAR, startIndex = 3)
        pumpUntil { player.mediaItemCount == 8 && player.currentMediaItemIndex == 3 }

        assertEquals(listOf(8), sizes)
        assertEquals(next.map { it.id }, playerIds())
        assertEquals(next[3].id, player.currentMediaItem!!.mediaId)
    }

    @Test
    fun `Shuffle loads the queue first and starts nothing until the order exists`() {
        val tracks = tracks(40)

        manager.addToPlaylist(tracks, autoPlay = true, shuffle = true, insertionMode = InsertionMode.CLEAR)
        pumpUntil { player.mediaItemCount == 40 && player.shuffleModeEnabled }

        assertEquals("one change for the queue itself", 1, timelineChanges)
        assertTrue(player.shuffleModeEnabled)
        assertFalse("nothing may start before the shuffle order is known", player.playWhenReady)
        assertTrue("the start is armed for the shuffled order", manager.getPrivateField("deferredPlay") != null)
    }

    @Test
    fun `append and play-next add their tracks in one timeline change each`() {
        val first = tracks(30, "a")
        manager.addToPlaylist(first, autoPlay = true, shuffle = false, insertionMode = InsertionMode.CLEAR, startIndex = 10)
        pumpUntil { player.mediaItemCount == 30 && player.playWhenReady }
        player.seekTo(10, 45_000)
        idle()
        timelineChanges = 0

        val appended = tracks(25, "b")
        manager.addToPlaylist(appended, autoPlay = false, shuffle = false, insertionMode = InsertionMode.APPEND)
        pumpUntil { player.mediaItemCount == 55 }
        assertEquals(1, timelineChanges)

        val next = tracks(5, "c")
        manager.addToPlaylist(next, autoPlay = false, shuffle = false, insertionMode = InsertionMode.AFTER_CURRENT)
        pumpUntil { player.mediaItemCount == 60 }
        assertEquals(2, timelineChanges)

        val expected = first.take(11).map { it.id } + next.map { it.id } +
            first.drop(11).map { it.id } + appended.map { it.id }
        assertEquals(expected, playerIds())
        assertEquals("the playing track is untouched", first[10].id, player.currentMediaItem!!.mediaId)
        assertEquals(45_000L, player.currentPosition)
    }

    @Test
    fun `an empty request leaves an empty queue and starts nothing`() {
        manager.addToPlaylist(emptyList(), autoPlay = true, shuffle = false, insertionMode = InsertionMode.CLEAR)
        pumpUntil(timeoutMs = 1_000) { false }

        assertEquals(0, player.mediaItemCount)
        assertTrue(player.currentTimeline.isEmpty)
    }

    @Test
    fun `a single track queue plays`() {
        val track = tracks(1)

        manager.addToPlaylist(track, autoPlay = true, shuffle = false, insertionMode = InsertionMode.CLEAR)
        pumpUntil { player.mediaItemCount == 1 && player.playWhenReady }

        assertEquals(1, timelineChanges)
        assertEquals(track[0].id, player.currentMediaItem!!.mediaId)
        assertTrue(player.playWhenReady)
    }

    // --- When the start can travel with the queue ----------------------------------------------

    @Test
    fun `the start travels with the queue only when the request itself decides it`() {
        fun start(
            mode: InsertionMode = InsertionMode.CLEAR,
            startIndex: Int? = null,
            autoPlay: Boolean = true,
            shuffle: Boolean = false,
            jukebox: Boolean = false,
            size: Int = 10
        ) = atomicQueueStartIndex(mode, startIndex, autoPlay, shuffle, jukebox, size)

        assertEquals("plain Play starts at the top", 0, start())
        assertEquals("a tapped track", 7, start(startIndex = 7, autoPlay = false))
        assertEquals("a tapped track with Shuffle requested", 7, start(startIndex = 7, shuffle = true))
        assertNull("whole-queue Shuffle: the first track is not known yet", start(shuffle = true))
        assertNull("load only: nothing may start", start(autoPlay = false))
        assertNull("append", start(mode = InsertionMode.APPEND, startIndex = 2))
        assertNull("play next", start(mode = InsertionMode.AFTER_CURRENT))
        assertNull("Jukebox: its setMediaItems() starts remote playback", start(jukebox = true, startIndex = 3))
        assertNull("an index outside the queue is never handed to the player", start(startIndex = 10))
        assertNull("an empty queue has no start", start(size = 0))
    }

    // --- Removal: the plan ------------------------------------------------------------------------

    @Test
    fun `adjacent positions collapse into ranges`() {
        assertEquals(emptyList<IntRange>(), contiguousRanges(emptyList()))
        assertEquals(listOf(3..3), contiguousRanges(listOf(3)))
        assertEquals(listOf(0..2, 5..5, 7..8), contiguousRanges(listOf(0, 1, 2, 5, 7, 8)))
    }

    @Test
    fun `removing both sides of the current item is two ranges`() {
        val toRemove = incompleteTrackIndicesToRemove(List(100) { false }, currentIndex = 40)

        assertEquals(
            QueueRemovalPlan.Ranges(listOf(0..39, 41..99)),
            plan(toRemove, size = 100, current = 40)
        )
    }

    @Test
    fun `a scattered set is rebuilt around the current item only when that is fewer mutations`() {
        // 4 separate runs: ranges are no worse than the 4-mutation rebuild.
        assertTrue(plan(listOf(1, 3, 5, 7), size = 10, current = 0) is QueueRemovalPlan.Ranges)

        // 5 separate runs: rebuild.
        assertEquals(
            QueueRemovalPlan.RebuildAroundCurrent(
                current = 4,
                keepBefore = listOf(0, 2),
                keepAfter = listOf(6, 8, 10)
            ),
            plan(listOf(1, 3, 5, 7, 9), size = 11, current = 4)
        )
    }

    @Test
    fun `a rebuild is never chosen when it could change what plays`() {
        val scattered = listOf(1, 3, 5, 7, 9)

        assertTrue(
            "nothing is current: there is no anchor to rebuild around",
            plan(scattered, size = 11, current = -1) is QueueRemovalPlan.Ranges
        )
        assertTrue(
            "the current item is itself being removed",
            plan(scattered, size = 11, current = 5) is QueueRemovalPlan.Ranges
        )
        assertEquals(
            "Jukebox has no range removal",
            QueueRemovalPlan.Individually(scattered),
            plan(scattered, size = 11, current = 4, ranges = false)
        )
        assertEquals(QueueRemovalPlan.None, plan(emptyList(), size = 11, current = 4))
    }

    // --- Removal: applied to the player ----------------------------------------------------------

    @Test
    fun `removing before and after the current item keeps it playing at its position`() {
        load(100, current = 40, positionMs = 73_000)
        val toRemove = incompleteTrackIndicesToRemove(List(100) { false }, currentIndex = 40)

        apply(plan(toRemove, size = 100, current = 40))

        assertEquals(2, timelineChanges)
        assertEquals(listOf(id(40)), playerIds())
        assertEquals(id(40), player.currentMediaItem!!.mediaId)
        assertEquals(73_000L, player.currentPosition)
    }

    @Test
    fun `removing only before or only after the current item`() {
        load(20, current = 10, positionMs = 5_000)
        apply(plan((0..9).toList(), size = 20, current = 10))
        assertEquals(1, timelineChanges)
        assertEquals((10..19).map(::id), playerIds())
        assertEquals(id(10), player.currentMediaItem!!.mediaId)
        assertEquals(5_000L, player.currentPosition)

        load(20, current = 10, positionMs = 5_000)
        apply(plan((11..19).toList(), size = 20, current = 10))
        assertEquals(1, timelineChanges)
        assertEquals((0..10).map(::id), playerIds())
        assertEquals(id(10), player.currentMediaItem!!.mediaId)
        assertEquals(5_000L, player.currentPosition)
    }

    @Test
    fun `a scattered set leaves the same queue as removing one by one, in four timeline changes`() {
        val downloaded = List(100) { it % 2 == 0 }
        val current = 51 // not downloaded, but playing: it is kept
        val toRemove = incompleteTrackIndicesToRemove(downloaded, current)

        load(100, current, positionMs = 12_000)
        apply(QueueRemovalPlan.Individually(toRemove))
        val expected = playerIds()
        assertEquals(toRemove.size, timelineChanges)

        load(100, current, positionMs = 12_000)
        val plan = plan(toRemove, size = 100, current = current)
        assertTrue(plan is QueueRemovalPlan.RebuildAroundCurrent)
        apply(plan)

        assertEquals(4, timelineChanges)
        assertEquals(expected, playerIds())
        assertEquals(id(current), player.currentMediaItem!!.mediaId)
        assertEquals(12_000L, player.currentPosition)
    }

    @Test
    fun `a shuffled queue is rebuilt in four mutations and gives its play order back`() {
        load(100, current = 51, positionMs = 12_000)
        player.shuffleModeEnabled = true
        player.repeatMode = Player.REPEAT_MODE_ALL
        idle()
        timelineChanges = 0
        val orders = mutableListOf<RxBus.ShufflePlay>()
        val subscription = RxBus.shufflePlayPublisher.subscribe { orders += it }
        val toRemove = incompleteTrackIndicesToRemove(List(100) { it % 2 == 0 }, 51)

        val plan = plan(toRemove, size = 100, current = 51)
        apply(plan)
        subscription.dispose()

        assertTrue("alternating tracks: far more than four runs, so a rebuild", plan is QueueRemovalPlan.RebuildAroundCurrent)
        assertEquals("four mutations, not one per run", 4, timelineChanges)
        assertTrue(player.shuffleModeEnabled)
        assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
        assertEquals(id(51), player.currentMediaItem!!.mediaId)
        assertEquals(12_000L, player.currentPosition)
        val survivors = (0 until 100).filter { it % 2 == 0 || it == 51 }
        assertEquals(survivors.map(::id), playerIds())

        assertEquals("one explicit order for the rebuilt queue", 1, orders.size)
        val event = orders.single()
        assertTrue(event.enabled)
        assertTrue("a complete order of the survivors", isValidShuffleOrder(event.order, survivors.map(::id), event.orderFingerprint))
    }

    @Test
    fun `the play order of the survivors is their order before, renumbered`() {
        // Not the player's own order here: a scrambled one, so the mapping is really exercised.
        val before = intArrayOf(7, 2, 9, 0, 4, 1, 8, 3, 6, 5)
        val removed = setOf(1, 3, 4, 8)

        val after = survivingShuffleOrder(before, removed, queueSize = 10)

        // survivors 0,2,5,6,7,9 become positions 0..5; they keep the order 7,2,9,0,6,5
        assertArrayEquals(intArrayOf(4, 1, 5, 0, 3, 2), after)
    }

    @Test
    fun `a queue without Shuffle is rebuilt without any order`() {
        load(100, current = 51, positionMs = 12_000)
        idle()
        timelineChanges = 0
        val orders = mutableListOf<RxBus.ShufflePlay>()
        val subscription = RxBus.shufflePlayPublisher.subscribe { orders += it }
        val toRemove = incompleteTrackIndicesToRemove(List(100) { it % 2 == 0 }, 51)

        apply(plan(toRemove, size = 100, current = 51))
        subscription.dispose()

        assertEquals(4, timelineChanges)
        assertEquals(emptyList<RxBus.ShufflePlay>(), orders)
    }

    @Test
    fun `a shuffled queue with few runs is still removed by ranges and keeps its order untouched`() {
        load(100, current = 51, positionMs = 12_000)
        player.shuffleModeEnabled = true
        idle()
        timelineChanges = 0
        val orders = mutableListOf<RxBus.ShufflePlay>()
        val subscription = RxBus.shufflePlayPublisher.subscribe { orders += it }

        val plan = plan(listOf(10, 11, 12, 70, 71), size = 100, current = 51)
        apply(plan)
        subscription.dispose()

        assertTrue(plan is QueueRemovalPlan.Ranges)
        assertEquals("one mutation per run", 2, timelineChanges)
        assertEquals("nothing was re-inserted, so nothing to give back", emptyList<RxBus.ShufflePlay>(), orders)
    }

    @Test
    fun `nothing to remove, an empty queue and a single item queue`() {
        load(1, current = 0, positionMs = 3_000)
        apply(plan(incompleteTrackIndicesToRemove(listOf(false), 0), size = 1, current = 0))
        assertEquals(0, timelineChanges)
        assertEquals(listOf(id(0)), playerIds())
        assertEquals(3_000L, player.currentPosition)

        // The single item is not playing (no current index) and not downloaded: it goes.
        load(1, current = 0, positionMs = 0)
        apply(plan(incompleteTrackIndicesToRemove(listOf(false), -1), size = 1, current = -1))
        assertEquals(1, timelineChanges)
        assertEquals(0, player.mediaItemCount)

        // An empty queue: the manager returns before touching the player.
        timelineChanges = 0
        manager.removeIncompleteTracksFromPlaylist()
        idle()
        assertEquals(0, timelineChanges)
    }

    // --- Helpers ----------------------------------------------------------------------------------

    private fun plan(
        toRemove: List<Int>,
        size: Int,
        current: Int,
        ranges: Boolean = true
    ) = planQueueRemoval(toRemove, size, current, ranges)

    /** Runs the manager's own removal code for [plan] against the queue now in the player. */
    private fun apply(plan: QueueRemovalPlan) {
        val queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val method = MediaPlayerManager::class.java.getDeclaredMethod(
            "applyQueueRemoval",
            QueueRemovalPlan::class.java,
            List::class.java
        ).apply { isAccessible = true }
        method.invoke(manager, plan, queue)
        idle()
    }

    /** Puts [size] items straight into the player and resets the change counter. */
    private fun load(size: Int, current: Int, positionMs: Long) {
        player.shuffleModeEnabled = false
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.setMediaItems(
            List(size) { buildMediaItem(title = "Song $it", mediaId = id(it), isPlayable = true) },
            current,
            positionMs
        )
        player.prepare()
        idle()
        timelineChanges = 0
    }

    private fun id(index: Int) = "t$index"

    private fun tracks(size: Int, prefix: String = "t"): List<Track> = List(size) { i ->
        Track(id = "$prefix$i", title = "Song $i", artist = "Artist", album = "Album", isDirectory = false)
    }.onEach { track ->
        // Make Track.toMediaItem() a pure cache hit so it never reaches FileUtil/Settings
        // (unloadable in this module's resource-less unit-test setup).
        val item = buildMediaItem(title = track.title!!, mediaId = track.id, isPlayable = true)
        seededItems += item
        MediaItemConverter.addToCache(track.id, item)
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
