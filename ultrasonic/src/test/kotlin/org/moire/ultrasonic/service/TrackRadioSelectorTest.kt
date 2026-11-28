/*
 * TrackRadioSelectorTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldNotContain
import org.junit.Test
import org.moire.ultrasonic.domain.Track

class TrackRadioSelectorTest {

    @Test
    fun `keeps seed first and excludes duplicate seed candidates`() {
        val seed = track("seed", artist = "Seed Artist")

        val radio = TrackRadioSelector.select(
            seed = seed,
            candidateGroups = listOf(listOf(seed, track("a"), track("b"))),
            targetSize = 10,
            minimumSize = 3
        )

        radio.first() shouldBeEqualTo seed
        radio.map { it.id } shouldBeEqualTo listOf("seed", "a", "b")
    }

    @Test
    fun `deduplicates candidates across fallback groups`() {
        val duplicate = track("dup", artist = "A")

        val radio = TrackRadioSelector.select(
            seed = track("seed"),
            candidateGroups = listOf(
                listOf(duplicate, track("one")),
                listOf(duplicate, track("two"))
            ),
            targetSize = 10,
            minimumSize = 4
        )

        radio.map { it.id } shouldBeEqualTo listOf("seed", "dup", "one", "two")
    }

    @Test
    fun `does not let one artist dominate while enough variety exists`() {
        val sameArtist = (1..8).map { track("same-$it", artist = "A") }
        val otherArtists = (1..8).map { track("other-$it", artist = "B$it") }

        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "A"),
            candidateGroups = listOf(sameArtist, otherArtists),
            targetSize = 10,
            minimumSize = 5
        )

        (radio.count { it.artist == "A" } <= 4) shouldBeEqualTo true
    }

    @Test
    fun `avoids three consecutive songs by the same artist when possible`() {
        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "A"),
            candidateGroups = listOf(
                listOf(
                    track("a1", artist = "A"),
                    track("a2", artist = "A"),
                    track("b1", artist = "B"),
                    track("a3", artist = "A")
                )
            ),
            targetSize = 10,
            minimumSize = 4
        )

        radio.windowed(3).map { window -> window.map { it.artist } } shouldNotContain
            listOf("A", "A", "A")
    }

    // --- Server-ranked candidates (#14) -------------------------------------------------------------------------------

    @Test
    fun `ranked candidates keep the server order and come before the fallbacks`() {
        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "S"),
            candidateGroups = listOf(listOf(track("f1"), track("f2"))),
            targetSize = 10,
            minimumSize = 3,
            rankedCandidates = listOf(track("r3"), track("r1"), track("r2"))
        )

        radio.map { it.id } shouldBeEqualTo listOf("seed", "r3", "r1", "r2", "f1", "f2")
    }

    @Test
    fun `ranked candidates are not limited per artist`() {
        val ranked = (1..9).flatMap { listOf(track("a$it", artist = "A"), track("b$it", artist = "B$it")) }

        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "A"),
            candidateGroups = emptyList(),
            targetSize = 30,
            minimumSize = 5,
            rankedCandidates = ranked
        )

        radio.count { it.artist == "A" } shouldBeEqualTo 10
        radio.map { it.id } shouldBeEqualTo listOf("seed") + ranked.map { it.id }
    }

    @Test
    fun `fallbacks keep their per-artist limit even after ranked songs of the same artist`() {
        val ranked = (1..6).flatMap { listOf(track("a$it", artist = "A"), track("b$it", artist = "B$it")) }

        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "S"),
            candidateGroups = listOf((1..5).map { track("fa$it", artist = "A") } + track("fz", artist = "Z")),
            targetSize = 30,
            minimumSize = 5,
            rankedCandidates = ranked
        )

        radio.map { it.id }.filter { it.startsWith("fa") } shouldBeEqualTo emptyList()
        radio.map { it.id }.last() shouldBeEqualTo "fz"
    }

    @Test
    fun `a run of three from one ranked artist is deferred, not dropped`() {
        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "S"),
            candidateGroups = emptyList(),
            targetSize = 10,
            minimumSize = 3,
            rankedCandidates = listOf(
                track("a1", artist = "A"), track("a2", artist = "A"), track("a3", artist = "A"),
                track("b1", artist = "B"), track("c1", artist = "C")
            )
        )

        radio.map { it.id } shouldBeEqualTo listOf("seed", "a1", "a2", "b1", "a3", "c1")
    }

    @Test
    fun `duplicates, videos and the seed are removed from ranked candidates and from the groups after them`() {
        val clip = Track(id = "clip", title = "clip", artist = "V", isVideo = true)

        val radio = TrackRadioSelector.select(
            seed = track("seed"),
            candidateGroups = listOf(listOf(track("r1"), track("f1"), clip)),
            targetSize = 10,
            minimumSize = 3,
            rankedCandidates = listOf(track("r1"), track("seed"), clip, track("r2"), track("r1"))
        )

        radio.map { it.id } shouldBeEqualTo listOf("seed", "r1", "r2", "f1")
    }

    @Test
    fun `below the minimum the limits are relaxed using only the candidates, nothing else is added`() {
        val ranked = (1..8).map { track("a$it", artist = "A") }

        val radio = TrackRadioSelector.select(
            seed = track("seed", artist = "S"),
            candidateGroups = emptyList(),
            targetSize = 30,
            minimumSize = 6,
            rankedCandidates = ranked
        )

        radio.map { it.id } shouldBeEqualTo listOf("seed") + ranked.map { it.id }
    }

    @Test
    fun `the queue never exceeds the target`() {
        val radio = TrackRadioSelector.select(
            seed = track("seed"),
            candidateGroups = listOf((1..40).map { track("f$it") }),
            targetSize = 12,
            minimumSize = 5,
            rankedCandidates = (1..40).map { track("r$it") }
        )

        radio.size shouldBeEqualTo 12
        radio.map { it.id }.take(4) shouldBeEqualTo listOf("seed", "r1", "r2", "r3")
    }

    private fun track(id: String, artist: String = id, artistId: String? = null): Track =
        Track(id = id, title = id, artist = artist, artistId = artistId)
}
