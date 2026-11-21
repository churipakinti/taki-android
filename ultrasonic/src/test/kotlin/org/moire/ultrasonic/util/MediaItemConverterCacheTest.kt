/*
 * MediaItemConverterCacheTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import androidx.media3.common.MediaItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.moire.ultrasonic.domain.Track
import org.robolectric.RobolectricTestRunner

/**
 * The converter caches hold [MediaItemConverter.CACHE_SIZE] entries each, evict the least recently
 * used entry first, and stay consistent with each other and with the like toggle.
 *
 * Measured reason for the size (Pixel 7, docs/technical/TAKI_QUEUE_SCALABILITY.md): a queue larger
 * than the cache misses on every item of every pass, which cost 395 ms per transition at 1,000
 * tracks against 9 ms when the queue fits.
 */
@RunWith(RobolectricTestRunner::class)
class MediaItemConverterCacheTest {

    private val capacity = MediaItemConverter.CACHE_SIZE

    @Before
    @After
    fun clearCaches() {
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
    }

    private fun item(id: String): MediaItem =
        buildMediaItem(title = "Title $id", mediaId = id, isPlayable = true, artist = "Artist")

    private fun track(id: String) = Track(id = id, title = "Title $id", artist = "Artist", isDirectory = false)

    private fun add(prefix: String, count: Int, from: Int = 0) {
        for (i in from until from + count) {
            MediaItemConverter.addToCache("$prefix$i", item("$prefix$i"))
            MediaItemConverter.addToCache("$prefix$i", track("$prefix$i"))
        }
    }

    private fun cached(prefix: String, i: Int) =
        MediaItemConverter.mediaItemCache["$prefix$i"]?.get() != null &&
            MediaItemConverter.trackCache["$prefix$i"]?.get() != null

    private fun countCached(prefix: String, range: IntRange) = range.count { cached(prefix, it) }

    // --- Capacity -----------------------------------------------------------------------------

    @Test
    fun `both caches hold the full capacity`() {
        assertEquals(capacity, MediaItemConverter.mediaItemCache.capacity)
        assertEquals(capacity, MediaItemConverter.trackCache.capacity)

        add("q", capacity)

        assertEquals(capacity, MediaItemConverter.mediaItemCache.size)
        assertEquals(capacity, MediaItemConverter.trackCache.size)
        assertEquals(capacity, countCached("q", 0 until capacity))
    }

    @Test
    fun `one entry more evicts only the oldest, in each cache`() {
        add("q", capacity + 1)

        assertEquals(capacity, MediaItemConverter.mediaItemCache.size)
        assertEquals(capacity, MediaItemConverter.trackCache.size)
        assertNull(MediaItemConverter.mediaItemCache["q0"])
        assertNull(MediaItemConverter.trackCache["q0"])
        assertEquals(capacity, countCached("q", 1..capacity))
    }

    @Test
    fun `the two caches are independent`() {
        // Only items: the track cache is untouched, and the other way round.
        repeat(capacity + 5) { MediaItemConverter.addToCache("only-item-$it", item("only-item-$it")) }

        assertEquals(capacity, MediaItemConverter.mediaItemCache.size)
        assertEquals(0, MediaItemConverter.trackCache.size)

        repeat(10) { MediaItemConverter.addToCache("only-track-$it", track("only-track-$it")) }

        assertEquals(capacity, MediaItemConverter.mediaItemCache.size)
        assertEquals(10, MediaItemConverter.trackCache.size)
    }

    // --- Browsing and searching share the caches ----------------------------------------------

    @Test
    fun `browsing other lists leaves a queue that fits with them untouched`() {
        val queue = 500
        add("q", queue)

        // About ten browse lists of 100, and a search: 1,000 other items.
        add("b", 1_000)

        assertEquals(queue, countCached("q", 0 until queue))
        assertEquals(1_000, countCached("b", 0 until 1_000))
    }

    @Test
    fun `browsing beyond the free room evicts the oldest queue entries, and only those`() {
        val queue = 500
        add("q", queue)

        // 2,000 other items: the queue and the browse entries no longer fit together.
        add("b", capacity)

        assertEquals("the browse entries all fit", capacity, countCached("b", 0 until capacity))
        assertEquals("the whole queue was pushed out", 0, countCached("q", 0 until queue))
    }

    @Test
    fun `queue entries that are read stay ahead of browse entries`() {
        val queue = 500
        add("q", queue)
        add("b", 1_000, from = 0)
        // Playback reads the queue entries (publishing the queue, saving the state).
        for (i in 0 until queue) {
            MediaItemConverter.mediaItemCache["q$i"]
            MediaItemConverter.trackCache["q$i"]
        }

        add("b", 1_000, from = 1_000)

        assertEquals("recently read queue entries survive", queue, countCached("q", 0 until queue))
        assertEquals("the oldest browse entries went instead", 0, countCached("b", 0 until 500))
        assertEquals("the newer browse entries are all there", 1_500, countCached("b", 500 until 2_000))
    }

    // --- Consistency with the like toggle -----------------------------------------------------

    @Test
    fun `liking a track drops only that track from the caches`() {
        add("q", 1_000)

        val liked = item("q42")
        MediaItemConverter.addToCache("q42", liked)
        MediaItemConverter.addToCache("q42", track("q42"))
        liked.setStarred(true)

        assertNull(MediaItemConverter.mediaItemCache["q42"]?.get())
        assertNull(MediaItemConverter.trackCache["q42"]?.get())
        assertEquals(999, (0 until 1_000).count { it != 42 && cached("q", it) })
    }

    @Test
    fun `a cached track and item answer for the same id`() {
        add("q", 10)

        for (i in 0 until 10) {
            val cachedItem = MediaItemConverter.mediaItemCache["q$i"]?.get()
            val cachedTrack = MediaItemConverter.trackCache["q$i"]?.get()
            assertNotNull(cachedItem)
            assertNotNull(cachedTrack)
            assertEquals("q$i", cachedItem!!.mediaId)
            assertEquals("q$i", cachedTrack!!.id)
        }
    }

    @Test
    fun `entries added in bulk are all readable and counted once`() {
        add("q", 1_500)

        assertEquals(1_500, MediaItemConverter.mediaItemCache.size)
        assertEquals(1_500, MediaItemConverter.trackCache.size)
        assertTrue(countCached("q", 0 until 1_500) == 1_500)
    }
}
