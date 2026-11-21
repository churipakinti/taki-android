/*
 * QueueLimitCacheGuardTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import org.junit.Assert.assertTrue
import org.junit.Test
import org.moire.ultrasonic.util.MediaItemConverter

/**
 * The converter caches were sized from measurements taken with queues of up to 1,000 tracks
 * (docs/technical/TAKI_QUEUE_SCALABILITY.md, "Stage 0"). A queue larger than the cache misses on
 * every item of every full-queue pass, which cost 395 ms per transition at 1,000 tracks on a
 * Pixel 7. These tests fail when [MAX_QUEUE_SIZE] is raised past what that evidence covers, so
 * the limit and the cache are reviewed together.
 */
class QueueLimitCacheGuardTest {

    @Test
    fun `the converter caches hold at least twice the queue limit`() {
        assertTrue(
            "MAX_QUEUE_SIZE=$MAX_QUEUE_SIZE needs converter caches of at least ${MAX_QUEUE_SIZE * 2} entries " +
                "(browse and search lists share them) but MediaItemConverter.CACHE_SIZE is " +
                "${MediaItemConverter.CACHE_SIZE}. Raise the cache and re-measure with the Stage 0 harness " +
                "before raising the limit.",
            MAX_QUEUE_SIZE * 2 <= MediaItemConverter.CACHE_SIZE
        )
    }

    @Test
    fun `the queue limit stays within the largest queue that was measured`() {
        assertTrue(
            "MAX_QUEUE_SIZE=$MAX_QUEUE_SIZE is above $VALIDATED_QUEUE_SIZE, the largest queue measured in " +
                "Stage 0. Measure the larger queue (transition latency, main-thread blocking, heap) and " +
                "update TAKI_QUEUE_SCALABILITY.md and this test together.",
            MAX_QUEUE_SIZE <= VALIDATED_QUEUE_SIZE
        )
    }

    private companion object {
        /** The largest queue exercised on a device in Stage 0. */
        const val VALIDATED_QUEUE_SIZE = 1_000
    }
}
