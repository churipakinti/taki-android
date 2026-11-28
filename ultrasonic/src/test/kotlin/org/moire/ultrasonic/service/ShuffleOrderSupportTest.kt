/*
 * ShuffleOrderSupportTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.test.core.app.ApplicationProvider
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The explicit shuffle order: what identifies a queue, when an order may be applied to it, how the
 * order of the survivors of a removal is derived, and that a real Media3 player given an order plays in
 * exactly that order (and in a new random one when it is not).
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class ShuffleOrderSupportTest {

    private var player: ExoPlayer? = null

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
    }

    @After
    fun tearDown() {
        player?.release()
    }

    private fun ids(count: Int, prefix: String = "q") = List(count) { "$prefix$it" }

    private fun randomOrder(size: Int, seed: Long): IntArray {
        val order = IntArray(size) { it }
        val random = Random(seed)
        for (i in size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            val swap = order[i]; order[i] = order[j]; order[j] = swap
        }
        return order
    }

    // --- Fingerprint ------------------------------------------------------------------------------------------

    @Test
    fun `a fingerprint is stable and depends on the ids and their order`() {
        val queue = ids(50)

        assertEquals(queueFingerprint(queue), queueFingerprint(ids(50)))
        assertNotEquals(queueFingerprint(queue), queueFingerprint(queue.reversed()))
        assertNotEquals(queueFingerprint(queue), queueFingerprint(queue.drop(1)))
        assertNotEquals(queueFingerprint(queue), queueFingerprint(ids(50, "r")))
        assertNotEquals(
            "where one id ends and the next begins matters",
            queueFingerprint(listOf("ab", "c")),
            queueFingerprint(listOf("a", "bc"))
        )
        assertEquals(queueFingerprint(emptyList()), queueFingerprint(emptyList()))
    }

    @Test
    fun `distinct queues do not collide in practice`() {
        val random = Random(5)
        val seen = HashSet<Long>()
        repeat(5_000) { n ->
            val queue = List(1 + random.nextInt(40)) { "id-${random.nextInt(1_000)}-$n" }
            seen += queueFingerprint(queue)
        }
        assertEquals(5_000, seen.size)
    }

    // --- Validation ---------------------------------------------------------------------------------------------

    @Test
    fun `a complete order recorded for this queue is valid`() {
        val queue = ids(40)
        val order = randomOrder(40, 1)

        assertTrue(isValidShuffleOrder(order, queue, queueFingerprint(queue)))
    }

    @Test
    fun `an order that is not a complete permutation is refused`() {
        val queue = ids(10)
        val fingerprint = queueFingerprint(queue)

        assertFalse("missing", isValidShuffleOrder(null, queue, fingerprint))
        assertFalse("no fingerprint", isValidShuffleOrder(randomOrder(10, 2), queue, null))
        assertFalse("empty", isValidShuffleOrder(IntArray(0), emptyList(), queueFingerprint(emptyList())))
        assertFalse("too short", isValidShuffleOrder(randomOrder(9, 2), queue, fingerprint))
        assertFalse("too long", isValidShuffleOrder(randomOrder(11, 2), queue, fingerprint))
        assertFalse("a position twice", isValidShuffleOrder(intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 8), queue, fingerprint))
        assertFalse("a position out of range", isValidShuffleOrder(intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 10), queue, fingerprint))
        assertFalse("a negative position", isValidShuffleOrder(intArrayOf(-1, 1, 2, 3, 4, 5, 6, 7, 8, 9), queue, fingerprint))
    }

    @Test
    fun `an order recorded for another queue of the same length is refused`() {
        val recordedFor = ids(30)
        val order = randomOrder(30, 3)
        val fingerprint = queueFingerprint(recordedFor)

        assertTrue(isValidShuffleOrder(order, recordedFor, fingerprint))
        assertFalse("other tracks", isValidShuffleOrder(order, ids(30, "other"), fingerprint))
        assertFalse("one track replaced", isValidShuffleOrder(order, recordedFor.toMutableList().also { it[7] = "new" }, fingerprint))
        assertFalse("same tracks, queue reordered", isValidShuffleOrder(order, recordedFor.reversed(), fingerprint))
        assertFalse("two tracks swapped", isValidShuffleOrder(order, recordedFor.toMutableList().also { it[0] = recordedFor[1]; it[1] = recordedFor[0] }, fingerprint))
    }

    // --- The order of the survivors ---------------------------------------------------------------------------

    @Test
    fun `removing nothing keeps the order, removing everything leaves none`() {
        val order = randomOrder(20, 4)

        assertArrayEquals(order, survivingShuffleOrder(order, emptySet(), 20))
        assertEquals(0, survivingShuffleOrder(order, (0 until 20).toSet(), 20).size)
    }

    @Test
    fun `the survivors keep their relative play order for any removal`() {
        val random = Random(11)
        repeat(300) {
            val size = 2 + random.nextInt(120)
            val before = randomOrder(size, random.nextLong())
            val removed = (0 until size).filter { random.nextInt(100) < 40 }.toSet()

            val after = survivingShuffleOrder(before, removed, size)

            val survivors = (0 until size).filter { it !in removed }
            assertEquals(survivors.size, after.size)
            // a permutation of the new positions
            assertEquals((0 until survivors.size).toList(), after.sorted())
            // and the survivors in the same relative order as before: map the new positions back
            val back = after.map { survivors[it] }
            assertEquals(before.filter { it !in removed }, back)
        }
    }

    @Test
    fun `an order with positions outside the queue gives no order`() {
        assertEquals(0, survivingShuffleOrder(intArrayOf(0, 1, 5), emptySet(), 3).size)
    }

    // --- Against a real Media3 player -------------------------------------------------------------------------

    private fun newPlayer(count: Int): ExoPlayer {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val exo = ExoPlayer.Builder(context).setLooper(Looper.getMainLooper()).build()
        player = exo
        exo.setMediaItems(List(count) { MediaItem.Builder().setMediaId("q$it").setUri("file:///none/$it").build() })
        shadowOf(Looper.getMainLooper()).idle()
        return exo
    }

    @Test
    fun `the play order of a timeline and its ids are read back as they are`() {
        val exo = newPlayer(60)
        val order = randomOrder(60, 6)
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(order, 1L)
        exo.shuffleModeEnabled = true
        shadowOf(Looper.getMainLooper()).idle()

        assertArrayEquals(order, exo.currentTimeline.shuffledWindowOrder())
        assertEquals(ids(60), exo.currentTimeline.windowMediaIds())
    }

    @Test
    fun `adding a queue to a shuffled player makes a new order, giving the saved one back restores it exactly`() {
        val saved = randomOrder(80, 7)
        // What a restore did before: shuffle on, an order for an empty queue, then the queue appended
        val exo = newPlayer(0)
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(IntArray(0), 3L)
        exo.shuffleModeEnabled = true
        exo.addMediaItems(List(80) { MediaItem.Builder().setMediaId("q$it").setUri("file:///none/$it").build() })
        shadowOf(Looper.getMainLooper()).idle()
        val own = exo.currentTimeline.shuffledWindowOrder()!!
        assertTrue("a complete order, but not the saved one", own.sorted() == (0 until 80).toList() && !own.contentEquals(saved))

        // What the fix does: the saved order, applied once the queue is in
        val event = RxBus.ShufflePlay(enabled = true, order = saved, orderFingerprint = queueFingerprint(ids(80)))
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(explicitShuffleOrder(event, exo.currentTimeline)!!, 4L)
        shadowOf(Looper.getMainLooper()).idle()

        assertArrayEquals(saved, exo.currentTimeline.shuffledWindowOrder())
    }

    @Test
    fun `Next and Previous follow the given order and Repeat All wraps in it`() {
        val exo = newPlayer(30)
        val order = randomOrder(30, 8)
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(order, 5L)
        exo.shuffleModeEnabled = true
        exo.repeatMode = Player.REPEAT_MODE_ALL
        exo.seekTo(order[10], 0L)
        shadowOf(Looper.getMainLooper()).idle()

        val forward = ArrayList<Int>()
        repeat(25) { exo.seekToNextMediaItem(); forward += exo.currentMediaItemIndex }
        // from play position 10: 11..29, then the wrap to 0.. in the same order
        assertEquals((11..29).map { order[it] } + (0..5).map { order[it] }, forward)

        val backward = ArrayList<Int>()
        repeat(7) { exo.seekToPreviousMediaItem(); backward += exo.currentMediaItemIndex }
        assertEquals((4 downTo 0).map { order[it] } + listOf(order[29], order[28]), backward)
    }

    @Test
    fun `an order is refused for a player that holds another queue`() {
        val exo = newPlayer(25)
        val order = randomOrder(25, 9)
        val own = exo.currentTimeline.shuffledWindowOrder()

        val stale = RxBus.ShufflePlay(true, order = order, orderFingerprint = queueFingerprint(ids(25, "old")))
        val short = RxBus.ShufflePlay(true, order = randomOrder(24, 9), orderFingerprint = queueFingerprint(ids(24)))
        val valid = RxBus.ShufflePlay(true, order = order, orderFingerprint = queueFingerprint(ids(25)))
        val none = RxBus.ShufflePlay(true)

        assertNull("recorded for other tracks", explicitShuffleOrder(stale, exo.currentTimeline))
        assertNull("recorded for a shorter queue", explicitShuffleOrder(short, exo.currentTimeline))
        assertNull("no order given", explicitShuffleOrder(none, exo.currentTimeline))
        assertArrayEquals(order, explicitShuffleOrder(valid, exo.currentTimeline))
        assertArrayEquals("refusing leaves the player's order alone", own, exo.currentTimeline.shuffledWindowOrder())
    }

    // --- An order that arrives before its queue ----------------------------------------------------------------

    private fun item(id: String) = MediaItem.Builder().setMediaId(id).setUri("file:///none/$id").build()

    @Test
    fun `an order waits for its queue and is handed out once, when the player holds exactly that queue`() {
        val exo = newPlayer(0)
        val order = randomOrder(20, 10)
        val pending = PendingShuffleOrder()
        pending.hold(RxBus.ShufflePlay(true, order = order, orderFingerprint = queueFingerprint(ids(20))))

        assertNull("the player is still empty", pending.take(exo.currentTimeline))
        exo.addMediaItems(ids(10).map(::item))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("half of the queue is in", pending.take(exo.currentTimeline))
        assertTrue("and it is still waiting", pending.isHolding)

        exo.addMediaItems(ids(20).drop(10).map(::item))
        shadowOf(Looper.getMainLooper()).idle()
        assertArrayEquals("the whole queue is in", order, pending.take(exo.currentTimeline))
        assertFalse(pending.isHolding)
        assertNull("handed out once", pending.take(exo.currentTimeline))
    }

    @Test
    fun `an order never matches a queue of the same length that holds other tracks`() {
        val exo = newPlayer(0)
        val pending = PendingShuffleOrder()
        pending.hold(RxBus.ShufflePlay(true, order = randomOrder(15, 11), orderFingerprint = queueFingerprint(ids(15))))

        exo.addMediaItems(ids(15, "other").map(::item))
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(pending.take(exo.currentTimeline))
        assertTrue("it keeps waiting until it is dropped", pending.isHolding)
    }

    @Test
    fun `an order is dropped by a newer one, by clear, and is not applied after that`() {
        val exo = newPlayer(15)
        val first = RxBus.ShufflePlay(true, order = randomOrder(15, 12), orderFingerprint = queueFingerprint(ids(15)))
        val second = RxBus.ShufflePlay(true, order = randomOrder(15, 13), orderFingerprint = queueFingerprint(ids(15)))
        val pending = PendingShuffleOrder()

        pending.hold(first)
        pending.hold(second)
        assertArrayEquals("the newer order replaces the older", second.order, pending.take(exo.currentTimeline))

        pending.hold(first)
        pending.clear()
        assertFalse(pending.isHolding)
        assertNull(pending.take(exo.currentTimeline))
    }

    @Test
    fun `a queue rebuilt in four mutations ends with the order of the survivors, whatever the intermediate states`() {
        // What the offline cleanup does: the player passes through other queues before the final one
        val exo = newPlayer(30)
        val before = randomOrder(30, 14)
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(before, 1L)
        exo.shuffleModeEnabled = true
        val removed = (0 until 30).filter { it % 2 == 1 && it != 7 }.toSet()
        val survivors = (0 until 30).filter { it !in removed }
        val order = survivingShuffleOrder(before, removed, 30)
        val pending = PendingShuffleOrder()
        pending.hold(RxBus.ShufflePlay(true, order = order, orderFingerprint = queueFingerprint(survivors.map { "q$it" })))

        val current = 7
        val seen = ArrayList<Boolean>()
        exo.removeMediaItems(current + 1, 30)
        seen += pending.take(exo.currentTimeline) != null
        exo.removeMediaItems(0, current)
        seen += pending.take(exo.currentTimeline) != null
        exo.addMediaItems(0, survivors.filter { it < current }.map { item("q$it") })
        seen += pending.take(exo.currentTimeline) != null
        exo.addMediaItems(survivors.count { it <= current }, survivors.filter { it > current }.map { item("q$it") })
        shadowOf(Looper.getMainLooper()).idle()
        val applied = pending.take(exo.currentTimeline)

        assertEquals("not applied to any intermediate queue", listOf(false, false, false), seen)
        assertArrayEquals(order, applied)
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(applied!!, 2L)
        shadowOf(Looper.getMainLooper()).idle()
        // the survivors play in the order they had before, as queue ids
        val expected = before.filter { it !in removed }.map { "q$it" }
        val actual = exo.currentTimeline.shuffledWindowOrder()!!.map { exo.getMediaItemAt(it).mediaId }
        assertEquals(expected, actual)
    }
}
