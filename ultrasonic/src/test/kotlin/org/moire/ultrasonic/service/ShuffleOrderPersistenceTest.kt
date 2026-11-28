/*
 * ShuffleOrderPersistenceTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Base64
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.util.Constants
import org.robolectric.RobolectricTestRunner

/**
 * The play order is saved with the queue it belongs to, and a state saved before the order was
 * recorded still reads. The old-format state below is a real stream written by the code as it was
 * before the two optional fields existed (three synthetic tracks, index 1, position 1234, Shuffle on,
 * Repeat All): Java serialization has to give those fields their defaults.
 */
@RunWith(RobolectricTestRunner::class)
class ShuffleOrderPersistenceTest {

    private lateinit var context: Context
    private val stateFile get() = File(context.filesDir, Constants.FILENAME_PLAYLIST_SER)

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
        context = ApplicationProvider.getApplicationContext()
        startKoin { modules(module { single<Context> { context } }) }
    }

    @After
    fun tearDown() {
        stopKoin()
        stateFile.delete()
    }

    private fun tracks(count: Int) = List(count) { Track(id = "s$it", title = "Song $it") }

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

    private fun fingerprint(queue: List<Track>) = queueFingerprint(queue.map { it.id })

    @Test
    fun `an order is saved with its queue and read back exactly`() {
        val queue = tracks(60)
        val saved = order(60, 1)
        PlaybackStateSerializer().serializeNow(queue, 17, 45_678, true, 2, saved, fingerprint(queue))

        val restored = PlaybackStateSerializer().deserializeNow()!!

        assertEquals(queue.map { it.id }, restored.songs.map { it.id })
        assertEquals(17, restored.currentPlayingIndex)
        assertEquals(45_678, restored.currentPlayingPosition)
        assertEquals(2, restored.repeatMode)
        assertTrue(restored.shufflePlay)
        assertArrayEquals(saved, restored.shuffleOrder)
        assertEquals(fingerprint(queue), restored.shuffleOrderFingerprint)
        assertTrue(isValidShuffleOrder(restored.shuffleOrder, restored.songs.map { it.id }, restored.shuffleOrderFingerprint))
    }

    @Test
    fun `the order is saved for the current track at the beginning, the middle and the end`() {
        val queue = tracks(40)
        val saved = order(40, 2)
        for (index in listOf(0, 20, 39)) {
            PlaybackStateSerializer().serializeNow(queue, index, 1_000 * index, true, 1, saved, fingerprint(queue))

            val restored = PlaybackStateSerializer().deserializeNow()!!

            assertEquals(index, restored.currentPlayingIndex)
            assertEquals(1_000 * index, restored.currentPlayingPosition)
            assertArrayEquals(saved, restored.shuffleOrder)
        }
    }

    @Test
    fun `no order is saved when Shuffle is off`() {
        val queue = tracks(10)
        PlaybackStateSerializer().serializeNow(queue, 3, 0, false, 0, order(10, 3), fingerprint(queue))

        val restored = PlaybackStateSerializer().deserializeNow()!!

        assertFalse(restored.shufflePlay)
        assertNull(restored.shuffleOrder)
        assertNull(restored.shuffleOrderFingerprint)
    }

    @Test
    fun `an order for a queue that was cut to the size limit is dropped`() {
        val queue = tracks(MAX_QUEUE_SIZE + 20)
        PlaybackStateSerializer().serializeNow(queue, 50, 0, true, 0, order(queue.size, 4), fingerprint(queue))

        val restored = PlaybackStateSerializer().deserializeNow()!!

        assertEquals("the queue itself is cut as before", MAX_QUEUE_SIZE, restored.songs.size)
        assertNull("an order of the whole queue means nothing for the cut one", restored.shuffleOrder)
        assertNull(restored.shuffleOrderFingerprint)
    }

    @Test
    fun `a state saved before orders were recorded still reads, without an order`() {
        stateFile.parentFile!!.mkdirs()
        stateFile.writeBytes(Base64.getDecoder().decode(OLD_FORMAT_STATE.joinToString("")))

        val restored = PlaybackStateSerializer().deserializeNow()

        assertNotNull(restored)
        assertEquals(listOf("fx-a", "fx-b", "fx-c"), restored!!.songs.map { it.id })
        assertEquals(1, restored.currentPlayingIndex)
        assertEquals(1234, restored.currentPlayingPosition)
        assertTrue(restored.shufflePlay)
        assertEquals(2, restored.repeatMode)
        assertNull(restored.shuffleOrder)
        assertNull(restored.shuffleOrderFingerprint)
    }

    @Test
    fun `a new order is a structural change even when the queue and the index are the same`() {
        val serializer = PlaybackStateSerializer()
        val queue = tracks(30)
        val first = order(30, 5)
        val second = order(30, 6)

        fun signature(order: IntArray?, fingerprint: Long?) =
            serializer.structuralSignature(queue, 4, true, 0, order, fingerprint)

        assertEquals(signature(first, fingerprint(queue)), signature(first.copyOf(), fingerprint(queue)))
        assertNotEquals("reshuffled", signature(first, fingerprint(queue)), signature(second, fingerprint(queue)))
        assertNotEquals("shuffled, then not", signature(first, fingerprint(queue)), signature(null, null))
        assertNotEquals("same positions, another queue", signature(first, 1L), signature(first, 2L))
    }

    @Test
    fun `a position checkpoint keeps the order of the queue it re-saves`() {
        val serializer = PlaybackStateSerializer()
        serializer.startFresh()
        val queue = tracks(25)
        val saved = order(25, 7)
        serializer.serializeNow(queue, 5, 1_000, true, 0, saved, fingerprint(queue))

        serializer.serializeCheckpointAsync(5, 21_000, true, 0)
        val deadline = System.currentTimeMillis() + 10_000
        var restored = PlaybackStateSerializer().deserializeNow()!!
        while (restored.currentPlayingPosition != 21_000 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            restored = PlaybackStateSerializer().deserializeNow()!!
        }

        assertEquals("the checkpoint was written", 21_000, restored.currentPlayingPosition)
        assertArrayEquals("and it kept the order", saved, restored.shuffleOrder)
        assertEquals(fingerprint(queue), restored.shuffleOrderFingerprint)
    }

    private companion object {
        val OLD_FORMAT_STATE = listOf(
            "rO0ABXNyACpvcmcubW9pcmUudWx0cmFzb25pYy5zZXJ2aWNlLlBsYXliYWNrU3RhdGX/////7oG6jQIABUkAE2N1cnJlbnRQbGF5",
            "aW5nSW5kZXhJABZjdXJyZW50UGxheWluZ1Bvc2l0aW9uSQAKcmVwZWF0TW9kZVoAC3NodWZmbGVQbGF5TAAFc29uZ3N0ABBMamF2",
            "YS91dGlsL0xpc3Q7eHAAAAABAAAE0gAAAAIBc3IAGmphdmEudXRpbC5BcnJheXMkQXJyYXlMaXN02aQ8vs2IBtICAAFbAAFhdAAT",
            "W0xqYXZhL2xhbmcvT2JqZWN0O3hwdXIAJFtMb3JnLm1vaXJlLnVsdHJhc29uaWMuZG9tYWluLlRyYWNrOzxnqB1el4k/AgAAeHAA",
            "AAADc3IAIW9yZy5tb2lyZS51bHRyYXNvbmljLmRvbWFpbi5UcmFja9GpHDFy9jfkAgAjSQAQYm9va21hcmtQb3NpdGlvbkkACWNs",
            "b3NlbmVzc1oAC2lzRGlyZWN0b3J5WgAHaXNWaWRlb0kACHNlcnZlcklkWgAHc3RhcnJlZEwABWFsYnVtdAASTGphdmEvbGFuZy9T",
            "dHJpbmc7TAAHYWxidW1JZHEAfgAJTAAGYXJ0aXN0cQB+AAlMAAhhcnRpc3RJZHEAfgAJTAANYXZlcmFnZVJhdGluZ3QAEUxqYXZh",
            "L2xhbmcvRmxvYXQ7TAAHYml0UmF0ZXQAE0xqYXZhL2xhbmcvSW50ZWdlcjtMAAtjb250ZW50VHlwZXEAfgAJTAAIY292ZXJBcnRx",
            "AH4ACUwAB2NyZWF0ZWR0ABBMamF2YS91dGlsL0RhdGU7TAAKZGlzY051bWJlcnEAfgALTAAIZHVyYXRpb25xAH4AC0wABWdlbnJl",
            "cQB+AAlMAAhncm91cGluZ3EAfgAJTAACaWRxAH4ACUwACmxhc3RQbGF5ZWRxAH4ADEwABG5hbWVxAH4ACUwABnBhcmVudHEAfgAJ",
            "TAAEcGF0aHEAfgAJTAAJcGxheUNvdW50dAAQTGphdmEvbGFuZy9Mb25nO0wABHNpemVxAH4ADUwACXNvbmdDb3VudHEAfgANTAAG",
            "c3VmZml4cQB+AAlMAAV0aXRsZXEAfgAJTAAFdHJhY2txAH4AC0wAFXRyYW5zY29kZWRDb250ZW50VHlwZXEAfgAJTAAQdHJhbnNj",
            "b2RlZFN1ZmZpeHEAfgAJTAAEdHlwZXEAfgAJTAAKdXNlclJhdGluZ3EAfgALTAAEeWVhcnEAfgALeHAAAAAAAAAAAAAA/////wB0",
            "AA1GaXh0dXJlIEFsYnVtcHQADkZpeHR1cmUgQXJ0aXN0cHBwcHBwcHBwcHQABGZ4LWFwcHBwcHBwcHQACUZpeHR1cmUgQXBwcHBw",
            "cHNxAH4ACAAAAAAAAAAAAAD/////AHEAfgAPcHEAfgAQcHBwcHBwcHBwcHQABGZ4LWJwcHBwcHBwcHQACUZpeHR1cmUgQnBwcHBw",
            "cHNxAH4ACAAAAAAAAAAAAAD/////AHEAfgAPcHEAfgAQcHBwcHBwcHBwcHQABGZ4LWNwcHBwcHBwcHQACUZpeHR1cmUgQ3BwcHBw",
            "cA=="
        )
    }
}
