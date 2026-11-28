/*
 * TrackRadioQueueBuilderTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.moire.ultrasonic.domain.Artist
import org.moire.ultrasonic.domain.ArtistInfo
import org.moire.ultrasonic.domain.MusicDirectory
import org.moire.ultrasonic.domain.Track
import org.robolectric.RobolectricTestRunner

/**
 * #14: a song radio is built from what the server says is similar to the seed (`getSimilarSongs2`), in the
 * server's order, and only falls back to related artists and metadata when that does not fill the queue.
 * It never pads the queue with random songs, and it is discarded when the active server changes under it.
 */
@RunWith(RobolectricTestRunner::class)
class TrackRadioQueueBuilderTest {

    private val seed = Track(id = "seed", title = "Seed", artist = "Seed Artist", artistId = "seed-artist", genre = "Rock")

    private fun song(id: String, artist: String = "Artist $id", video: Boolean = false) =
        Track(id = id, title = id, artist = artist, artistId = "id-$artist", isVideo = video)

    private fun directory(vararg tracks: Track) = MusicDirectory().apply { addAll(tracks) }

    /** A service whose similar songs are [similar] and whose fallbacks are empty unless a test says otherwise. */
    private fun service(
        similar: List<Track>? = emptyList(),
        failure: Exception? = null,
        related: List<String> = emptyList(),
        topSongs: Map<String, List<Track>> = emptyMap(),
        genre: List<Track> = emptyList()
    ): MusicService = mock<MusicService>().also { svc ->
        svc.stub {
            onBlocking { getSimilarSongs(any(), any()) } doAnswer {
                failure?.let { throw it }
                similar.orEmpty()
            }
            onBlocking { getArtistInfo(any()) } doReturn ArtistInfo(
                similarArtists = related.map { Artist(id = "rel-$it", name = it) }
            )
            onBlocking { getTopSongs(any(), any()) } doAnswer { topSongs[it.getArgument<String>(0)].orEmpty() }
            onBlocking { getSongsByGenre(any(), any(), any()) } doReturn directory(*genre.toTypedArray())
            onBlocking { getRandomSongs(any()) } doReturn directory(*(1..50).map { song("random-$it") }.toTypedArray())
        }
    }

    private fun build(service: MusicService, server: () -> Int = { 1 }) =
        runBlocking { TrackRadioQueueBuilder(service, server).build(seed) }

    private fun ids(queue: List<Track>) = queue.map { it.id }

    // --- The server's similar songs come first, in the server's order -----------------------------------------------------

    @Test
    fun `the seed id is sent to the server with room to spare`() {
        val service = service(similar = (1..40).map { song("s$it") })

        build(service)

        runBlocking { verify(service).getSimilarSongs("seed", 50) }
    }

    @Test
    fun `a full answer makes the queue, in the server's order, without asking for anything else`() {
        val similar = (1..45).map { song("s$it") }
        val service = service(similar = similar)

        val queue = build(service)

        assertEquals(listOf("seed") + (1..29).map { "s$it" }, ids(queue))
        assertEquals(TrackRadioQueueBuilder.TARGET_SIZE, queue.size)
        runBlocking {
            verify(service, never()).getArtistInfo(any())
            verify(service, never()).getTopSongs(any(), any())
            verify(service, never()).getSongsByGenre(any(), any(), any())
            verify(service, never()).getRandomSongs(any())
        }
    }

    @Test
    fun `duplicates, videos and the seed itself are taken out of the answer`() {
        val similar = listOf(
            song("a"), song("seed"), song("b"), song("a"), song("clip", video = true), song("c"), song("b")
        ) + (1..40).map { song("x$it") }

        val queue = build(service(similar = similar))

        assertEquals("the seed is there once, first", listOf("seed", "a", "b", "c"), ids(queue).take(4))
        assertEquals(queue.size, ids(queue).distinct().size)
        assertFalse(ids(queue).contains("clip"))
        assertEquals(TrackRadioQueueBuilder.TARGET_SIZE, queue.size)
    }

    // --- Artist diversity -------------------------------------------------------------------------------------------------

    @Test
    fun `one artist is not capped across the queue, only a run of three is broken up`() {
        // The server ranks the seed's own artist highly: 10 of its songs among others, never three in a row
        val similar = (1..40).flatMap { n ->
            if (n % 2 == 1 && n <= 19) {
                listOf(song("same$n", artist = "Same Artist"))
            } else {
                listOf(song("other$n", artist = "Other $n"))
            }
        }

        val queue = build(service(similar = similar))

        assertEquals(
            "all ten songs of that artist the server ranked are kept (no global limit)",
            10,
            queue.count { it.artist == "Same Artist" }
        )
        assertEquals(listOf("seed") + similar.take(29).map { it.id }, ids(queue))
    }

    @Test
    fun `a run of the same artist is broken up without dropping or reordering the others`() {
        val similar = listOf(
            song("a1", "A"), song("a2", "A"), song("a3", "A"), song("b1", "B"), song("c1", "C")
        ) + (1..40).map { song("x$it") }

        val queue = build(service(similar = similar))

        assertEquals(listOf("seed", "a1", "a2", "b1", "a3", "c1"), ids(queue).take(6))
        assertFalse(queue.windowed(3).any { w -> w.map { it.artist }.distinct().size == 1 })
    }

    // --- Nothing similar: coherent fallbacks, never random ------------------------------------------------------------------

    @Test
    fun `an empty answer uses the seed artist, related artists and the genre, in that order, and no random songs`() {
        val service = service(
            similar = emptyList(),
            related = listOf("Related One", "Related Two"),
            topSongs = mapOf(
                "Seed Artist" to (1..5).map { song("own$it", "Seed Artist") },
                "Related One" to (1..4).map { song("r1-$it", "Related One") },
                "Related Two" to (1..4).map { song("r2-$it", "Related Two") }
            ),
            genre = (1..6).map { song("g$it") }
        )

        val queue = build(service)

        assertEquals("seed", queue.first().id)
        val order = ids(queue)
        assertTrue(order.indexOf("own1") < order.indexOf("r1-1"))
        assertTrue(order.indexOf("r1-1") < order.indexOf("r2-1"))
        assertTrue(order.indexOf("r2-1") < order.indexOf("g1"))
        assertTrue("short, not padded: ${queue.size}", queue.size < TrackRadioQueueBuilder.TARGET_SIZE)
        assertTrue(order.none { it.startsWith("random") })
        runBlocking { verify(service, never()).getRandomSongs(any()) }
    }

    @Test
    fun `a server that refuses or does not know the call is treated as having nothing similar`() {
        val failures = listOf(
            IOException("no route"),
            IllegalStateException("The server does not support this call"),
            RuntimeException("Requested data was not found")
        )
        for (failure in failures) {
            val service = service(
                failure = failure,
                topSongs = mapOf("Seed Artist" to (1..5).map { song("own$it", "Seed Artist") })
            )

            val queue = build(service)

            assertEquals(failure.toString(), listOf("seed", "own1", "own2", "own3", "own4", "own5").size, queue.size)
            assertTrue(ids(queue).containsAll(listOf("own1", "own5")))
            runBlocking { verify(service, never()).getRandomSongs(any()) }
        }
    }

    @Test
    fun `a sparse answer keeps its songs first and is then completed from the fallbacks`() {
        val service = service(
            similar = (1..5).map { song("s$it") },
            topSongs = mapOf("Seed Artist" to (1..6).map { song("own$it", "Seed Artist") }),
            genre = (1..4).map { song("g$it") }
        )

        val queue = build(service)

        assertEquals(listOf("seed", "s1", "s2", "s3", "s4", "s5"), ids(queue).take(6))
        assertTrue(ids(queue).containsAll(listOf("own1", "g1")))
        assertTrue(queue.size < TrackRadioQueueBuilder.TARGET_SIZE)
        assertEquals(queue.size, ids(queue).distinct().size)
    }

    @Test
    fun `when everything fails the queue is only the seed and the caller says there is not enough`() {
        val service = mock<MusicService>().also { svc ->
            svc.stub {
                onBlocking { getSimilarSongs(any(), any()) } doThrow IOException("down")
                onBlocking { getArtistInfo(any()) } doThrow IOException("down")
                onBlocking { getTopSongs(any(), any()) } doThrow IOException("down")
                onBlocking { getSongsByGenre(any(), any(), any()) } doThrow IOException("down")
            }
        }

        val queue = build(service)

        assertEquals(listOf("seed"), ids(queue))
    }

    // --- The server changes while the radio is being built ---------------------------------------------------------------------

    @Test
    fun `the result is discarded when the active server changes during the answer`() {
        var server = 1
        val service = mock<MusicService>().also { svc ->
            svc.stub {
                onBlocking { getSimilarSongs(any(), any()) } doAnswer {
                    server = 2 // the user switched servers while the request was in flight
                    (1..40).map { song("s$it") }
                }
            }
        }

        try {
            build(service) { server }
            fail("the radio of the old server must not be returned")
        } catch (expected: CancellationException) {
            // silent for the caller: the coroutine is cancelled, no toast
        }
        runBlocking { verify(service, never()).getTopSongs(any(), any()) }
    }

    @Test
    fun `nothing else is asked for once the server has changed, even if the answer was empty`() {
        var server = 1
        val service = mock<MusicService>().also { svc ->
            svc.stub {
                onBlocking { getSimilarSongs(any(), any()) } doAnswer {
                    server = 2
                    emptyList<Track>()
                }
            }
        }

        try {
            build(service) { server }
            fail("the radio of the old server must not be returned")
        } catch (expected: CancellationException) {
            // expected
        }
        runBlocking {
            verify(service, never()).getArtistInfo(any())
            verify(service, never()).getTopSongs(any(), any())
            verify(service, never()).getSongsByGenre(any(), any(), any())
        }
    }

    @Test
    fun `the result is discarded when the server changes while the fallbacks are fetched`() {
        var server = 1
        val service = mock<MusicService>().also { svc ->
            svc.stub {
                onBlocking { getSimilarSongs(any(), any()) } doReturn emptyList()
                onBlocking { getArtistInfo(any()) } doReturn ArtistInfo()
                onBlocking { getTopSongs(any(), any()) } doAnswer {
                    server = 2
                    (1..10).map { song("own$it", "Seed Artist") }
                }
                onBlocking { getSongsByGenre(any(), any(), any()) } doReturn directory(song("g1"))
            }
        }

        try {
            build(service) { server }
            fail("the radio of the old server must not be returned")
        } catch (expected: CancellationException) {
            // expected
        }
        runBlocking { verify(service, never()).getSongsByGenre(any(), any(), any()) }
    }

    @Test
    fun `a cancellation is passed on, not swallowed as an unavailable source`() {
        val service = mock<MusicService>().also { svc ->
            svc.stub {
                onBlocking { getSimilarSongs(any(), any()) } doThrow CancellationException("screen closed")
            }
        }

        try {
            build(service)
            fail("cancellation must propagate")
        } catch (expected: CancellationException) {
            // expected
        }
    }

    @Test
    fun `an unchanged server is not interrupted`() {
        val queue = build(service(similar = (1..40).map { song("s$it") })) { 7 }

        assertEquals(TrackRadioQueueBuilder.TARGET_SIZE, queue.size)
    }
}
