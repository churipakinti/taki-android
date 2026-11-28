/*
 * RestoredShuffleOrderTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.Random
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
import org.moire.ultrasonic.util.MediaItemConverter
import org.moire.ultrasonic.util.buildMediaItem
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Restoring a saved session gives the player the play order the session was saved with, but only a
 * complete order of exactly the restored queue. Everything else about the restore (the queue, the
 * current track, the position, Repeat and Shuffle) is unchanged by it.
 *
 * The order reaches the player through [RxBus.shufflePlayPublisher] (PlaybackService applies it, see
 * [explicitShuffleOrder] and its tests); here that event is what is observed.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class RestoredShuffleOrderTest {

    private val serializer: PlaybackStateSerializer = mock()
    private lateinit var manager: MediaPlayerManager
    private lateinit var player: FakeMedia3Player
    private val events = mutableListOf<RxBus.ShufflePlay>()
    private val subscription = RxBus.shufflePlayPublisher.subscribe { events += it }

    // The converter cache holds its entries weakly: keep the seeded items alive.
    private val seeded = mutableListOf<MediaItem>()

    private val queue = List(40) { Track(id = "r$it", title = "Song $it") }
    private val ids get() = queue.map { it.id }

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
        queue.forEach {
            val item = buildMediaItem(title = it.title ?: it.id, mediaId = it.id, isPlayable = true)
            seeded += item
            MediaItemConverter.addToCache(it.id, item)
        }
        manager = MediaPlayerManager(serializer, mock())
        player = FakeMedia3Player(Looper.getMainLooper())
        manager.setPrivateField("controller", player)
    }

    @After
    fun tearDown() {
        subscription.dispose()
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
        seeded.clear()
    }

    private fun order(size: Int, seed: Long): IntArray {
        val order = IntArray(size) { it }
        val random = Random(seed)
        for (i in size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            val swap = order[i]
            order[i] = order[j]
            order[j] = swap
        }
        return order
    }

    private fun state(
        index: Int,
        position: Int = 12_345,
        repeat: Int = Player.REPEAT_MODE_ALL,
        shuffle: Boolean = true,
        shuffleOrder: IntArray? = null,
        fingerprint: Long? = null
    ) = PlaybackState(queue, index, position, shuffle, repeat, shuffleOrder, fingerprint)

    private fun restoreAndWait(state: PlaybackState) {
        manager.restore(state, autoPlay = false)
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (player.mediaItemCount == queue.size && player.currentMediaItemIndex == state.currentPlayingIndex) break
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val orderEvents get() = events.filter { it.order != null }

    @Test
    fun `a valid saved order is given to the player once the queue is in`() {
        val saved = order(40, 1)

        restoreAndWait(state(index = 20, shuffleOrder = saved, fingerprint = queueFingerprint(ids)))

        assertEquals("one explicit order", 1, orderEvents.size)
        val event = orderEvents.single()
        assertTrue(event.enabled)
        assertArrayEquals(saved, event.order)
        assertEquals(queueFingerprint(ids), event.orderFingerprint)
        assertTrue("it is applied only to the queue that is now in the player", isValidShuffleOrder(event.order, playerIds(), event.orderFingerprint))
        assertTrue("and after the queue landed, not before", events.indexOf(event) > 0)
    }

    @Test
    fun `the queue, the current track, the position, Repeat and Shuffle are restored as before`() {
        val saved = order(40, 2)
        // The current track at the beginning, the middle and the end of the queue
        for (index in listOf(0, 20, 39)) {
            player = FakeMedia3Player(Looper.getMainLooper())
            manager.setPrivateField("controller", player)
            events.clear()

            restoreAndWait(state(index = index, position = 7_000 + index, shuffleOrder = saved, fingerprint = queueFingerprint(ids)))

            assertEquals(ids, playerIds())
            assertEquals(index, player.currentMediaItemIndex)
            assertEquals(7_000L + index, player.currentPosition)
            assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
            assertTrue(player.shuffleModeEnabled)
            assertEquals(1, orderEvents.size)
        }
    }

    @Test
    fun `a state saved before orders were recorded restores as it always did`() {
        restoreAndWait(state(index = 5))

        assertEquals(ids, playerIds())
        assertEquals(5, player.currentMediaItemIndex)
        assertTrue(player.shuffleModeEnabled)
        assertEquals("no order to give", emptyList<RxBus.ShufflePlay>(), orderEvents)
    }

    @Test
    fun `an order that is not a complete permutation is not applied`() {
        val duplicate = order(40, 3).also { it[5] = it[6] }
        val outOfRange = order(40, 3).also { it[0] = 40 }
        val short = order(39, 3)

        for (bad in listOf(duplicate, outOfRange, short)) {
            player = FakeMedia3Player(Looper.getMainLooper())
            manager.setPrivateField("controller", player)
            events.clear()

            restoreAndWait(state(index = 4, shuffleOrder = bad, fingerprint = queueFingerprint(ids)))

            assertEquals(ids, playerIds())
            assertEquals("the restore itself still works", 4, player.currentMediaItemIndex)
            assertEquals(emptyList<RxBus.ShufflePlay>(), orderEvents)
        }
    }

    @Test
    fun `an order recorded for another queue is not applied to this one`() {
        val other = List(40) { "other$it" }

        restoreAndWait(state(index = 4, shuffleOrder = order(40, 4), fingerprint = queueFingerprint(other)))

        assertEquals(ids, playerIds())
        assertEquals(emptyList<RxBus.ShufflePlay>(), orderEvents)
    }

    @Test
    fun `an order saved with Shuffle off is not applied`() {
        restoreAndWait(state(index = 4, shuffle = false, shuffleOrder = order(40, 5), fingerprint = queueFingerprint(ids)))

        assertFalse(player.shuffleModeEnabled)
        assertEquals(emptyList<RxBus.ShufflePlay>(), orderEvents)
    }

    @Test
    fun `a stale order is refused by the player side when the queue changed after the check`() {
        // The check at restore time and the player's own check use the same rule: an order is
        // applied only to the queue that carries its fingerprint.
        val saved = order(40, 6)
        val fingerprint = queueFingerprint(ids)
        restoreAndWait(state(index = 4, shuffleOrder = saved, fingerprint = fingerprint))
        val event = orderEvents.single()

        player.removeMediaItems(0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(explicitShuffleOrder(event, player.currentTimeline))
    }

    private fun playerIds() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
}
