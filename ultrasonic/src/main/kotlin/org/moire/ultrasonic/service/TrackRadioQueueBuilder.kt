/*
 * TrackRadioQueueBuilder.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import kotlinx.coroutines.CancellationException
import org.moire.ultrasonic.data.ActiveServerProvider
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.util.PerfMetrics
import timber.log.Timber

private const val RADIO_TARGET_SIZE = 30
private const val RADIO_MIN_SIZE = 15

// Asked for more than the queue needs: duplicates, videos and the seed itself are taken out of the answer.
private const val RADIO_SIMILAR_REQUEST_SIZE = 50
private const val RADIO_TOP_SONGS_PER_ARTIST = 12
private const val RADIO_RELATED_ARTIST_LIMIT = 4
private const val RADIO_GENRE_SIZE = 50

/**
 * Builds the finite queue of a song radio.
 *
 * 1. **The server's own idea of similar songs** ([MusicService.getSimilarSongs], `getSimilarSongs2`),
 *    in the order the server ranks them. This is where a similarity plugin on the server (AudioMuse on
 *    Navidrome, for one) shows up; Taki neither knows nor asks whether one is installed, it uses
 *    whatever the server answers.
 * 2. Only if that does not fill the queue (the server answered nothing, refused, is too old, or found
 *    only a few songs): the seed artist's top songs, the top songs of related artists, and songs of the
 *    seed's genre, in that order.
 *
 * There is no random filler: a radio that cannot find enough related songs is short, not arbitrary.
 *
 * If the active server changes while the queue is being built the result is discarded by cancelling:
 * the songs (and the seed's id) belong to a server that is no longer the one in use.
 */
class TrackRadioQueueBuilder(
    private val musicService: MusicService,
    private val activeServerId: () -> Int = { ActiveServerProvider.getActiveServerId() }
) {
    companion object {
        // Exposed so callers can tell the user when the generated radio came back shorter than
        // usual.
        const val TARGET_SIZE = RADIO_TARGET_SIZE
    }

    suspend fun build(seed: Track): List<Track> {
        val perfToken = PerfMetrics.start("track_radio_generate")
        val server = activeServerId()

        val similar = fetch("track_radio_similar") {
            musicService.getSimilarSongs(seed.id, RADIO_SIMILAR_REQUEST_SIZE)
        }.orEmpty()
        ensureServerUnchanged(server)

        // What the server ranked is usable if it survives the clean-up: the seed itself, duplicates and
        // videos are not songs to add. Only when it does not fill the queue are the fallbacks asked for.
        val usableSimilar = similar.distinctBy { it.id }.count { it.id != seed.id && !it.isVideo }
        val fallbacks = if (usableSimilar < RADIO_TARGET_SIZE - 1) fetchFallbacks(seed, server) else FALLBACKS_NOT_NEEDED

        val queue = TrackRadioSelector.select(
            seed = seed,
            candidateGroups = fallbacks.groups,
            targetSize = RADIO_TARGET_SIZE,
            minimumSize = RADIO_MIN_SIZE,
            rankedCandidates = similar
        )

        Timber.i(
            "Track radio generated: seed=%s similar=%d usable=%d fallbackGroups=%d finalSize=%d",
            seed.id,
            similar.size,
            usableSimilar,
            fallbacks.groups.size,
            queue.size
        )
        PerfMetrics.end("track_radio_generate", perfToken)

        return queue
    }

    private class Fallbacks(val groups: List<List<Track>>)

    private val FALLBACKS_NOT_NEEDED = Fallbacks(emptyList())

    private suspend fun fetchFallbacks(seed: Track, server: Int): Fallbacks {
        val candidates = mutableListOf<List<Track>>()

        val relatedArtists = seed.artistId
            ?.let { artistId ->
                fetch("track_radio_artist_info") { musicService.getArtistInfo(artistId) }
            }
            ?.similarArtists
            .orEmpty()
            .take(RADIO_RELATED_ARTIST_LIMIT)
        ensureServerUnchanged(server)

        if (!seed.artist.isNullOrBlank()) {
            candidates += fetch("track_radio_seed_artist_top") {
                musicService.getTopSongs(seed.artist!!, RADIO_TOP_SONGS_PER_ARTIST)
            }.orEmpty()
        }

        relatedArtists.forEach { artist ->
            val artistName = artist.name?.takeIf { it.isNotBlank() }
            if (artistName != null) {
                ensureServerUnchanged(server)
                candidates += fetch("track_radio_related_artist_top") {
                    musicService.getTopSongs(artistName, RADIO_TOP_SONGS_PER_ARTIST)
                }.orEmpty()
            }
        }

        if (!seed.genre.isNullOrBlank()) {
            ensureServerUnchanged(server)
            candidates += fetch("track_radio_genre") {
                musicService.getSongsByGenre(seed.genre!!, RADIO_GENRE_SIZE, 0).getTracks()
            }.orEmpty()
        }
        ensureServerUnchanged(server)

        return Fallbacks(candidates)
    }

    private fun ensureServerUnchanged(server: Int) {
        if (activeServerId() != server) {
            Timber.i("Track radio discarded: the active server changed while it was being built")
            throw CancellationException("The active server changed while the radio was being built")
        }
    }

    private suspend fun <T> fetch(label: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.i(error, "%s unavailable while building track radio", label)
        null
    }
}
