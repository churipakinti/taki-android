/*
 * TrackRadioSelector.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import org.moire.ultrasonic.domain.Track

object TrackRadioSelector {
    private const val MAX_PER_ARTIST = 4
    private const val MAX_CONSECUTIVE_PER_ARTIST = 2

    /**
     * The radio queue: [seed] first, then [rankedCandidates] (what the server found similar, best match
     * first), then [candidateGroups] (fallbacks built from related artists and metadata) if the queue is
     * not full yet.
     *
     * The server's ranking is kept: [rankedCandidates] go in as they come, without any limit per artist
     * (the server decided how related they are), and only a run of more than
     * [MAX_CONSECUTIVE_PER_ARTIST] songs by one artist is broken up by putting the third one back until
     * another artist's song has been placed. The fallback groups keep their per-artist limit, because
     * they are a coarser signal. Duplicates and videos never get in, and the seed appears only once, as
     * the first song. If the queue is still below [minimumSize] the limits are relaxed, never for
     * unrelated songs: nothing outside the candidates is added.
     */
    fun select(
        seed: Track,
        candidateGroups: List<List<Track>>,
        targetSize: Int,
        minimumSize: Int,
        rankedCandidates: List<Track> = emptyList()
    ): List<Track> {
        val selected = mutableListOf(seed)
        val seenIds = mutableSetOf(seed.id)
        val ranked = rankedCandidates
            .filterNot { it.isVideo }
            .filter { seenIds.add(it.id) }
        val candidates = candidateGroups
            .asSequence()
            .flatten()
            .filterNot { it.isVideo }
            .filter { seenIds.add(it.id) }
            .toList()

        addRanked(selected, ranked, targetSize)
        addCandidates(
            selected = selected,
            candidates = candidates,
            targetSize = targetSize,
            enforceArtistLimit = true,
            avoidLongBlocks = true
        )

        val everything = ranked + candidates
        if (selected.size < minimumSize) {
            addCandidates(
                selected = selected,
                candidates = everything,
                targetSize = targetSize,
                enforceArtistLimit = false,
                avoidLongBlocks = true
            )
        }

        if (selected.size < minimumSize) {
            addCandidates(
                selected = selected,
                candidates = everything,
                targetSize = targetSize,
                enforceArtistLimit = false,
                avoidLongBlocks = false
            )
        }

        return selected.take(targetSize)
    }

    /**
     * Adds [ranked] in the server's order. A song that would make a third in a row by one artist waits,
     * and goes in as soon as another artist's song has been placed, so it moves down by a place or two
     * rather than to the end of the list.
     */
    private fun addRanked(selected: MutableList<Track>, ranked: List<Track>, targetSize: Int) {
        val waiting = mutableListOf<Track>()

        fun placeWaiting() {
            var placed = true
            while (placed && selected.size < targetSize) {
                placed = false
                val next = waiting.firstOrNull { !selected.wouldCreateLongArtistBlock(it) } ?: return
                waiting.remove(next)
                selected += next
                placed = true
            }
        }

        for (candidate in ranked) {
            if (selected.size >= targetSize) return
            if (selected.wouldCreateLongArtistBlock(candidate)) {
                waiting += candidate
            } else {
                selected += candidate
                placeWaiting()
            }
        }
        placeWaiting()
    }

    private fun addCandidates(
        selected: MutableList<Track>,
        candidates: List<Track>,
        targetSize: Int,
        enforceArtistLimit: Boolean,
        avoidLongBlocks: Boolean
    ) {
        val selectedIds = selected.mapTo(mutableSetOf()) { it.id }

        do {
            var addedThisPass = false
            for (candidate in candidates) {
                if (selected.size >= targetSize) return
                if (candidate.id in selectedIds) continue
                if (enforceArtistLimit && selected.artistCount(candidate) >= MAX_PER_ARTIST) {
                    continue
                }
                if (avoidLongBlocks && selected.wouldCreateLongArtistBlock(candidate)) continue
                selectedIds += candidate.id
                selected += candidate
                addedThisPass = true
            }
        } while (addedThisPass && selected.size < targetSize)
    }

    private fun List<Track>.artistCount(candidate: Track): Int {
        val artistKey = candidate.artistKey() ?: return 0
        return count { it.artistKey() == artistKey }
    }

    private fun List<Track>.wouldCreateLongArtistBlock(candidate: Track): Boolean {
        val artistKey = candidate.artistKey() ?: return false
        val tail = takeLast(MAX_CONSECUTIVE_PER_ARTIST)
        return tail.size == MAX_CONSECUTIVE_PER_ARTIST && tail.all { it.artistKey() == artistKey }
    }

    private fun Track.artistKey(): String? =
        artistId?.takeIf { it.isNotBlank() } ?: artist?.lowercase()?.takeIf { it.isNotBlank() }
}
