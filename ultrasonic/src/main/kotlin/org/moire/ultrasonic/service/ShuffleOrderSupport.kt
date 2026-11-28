/*
 * ShuffleOrderSupport.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline

/*
 * An explicit shuffle order: which queue positions play in which order while Shuffle is on.
 *
 * Media3 inserts items added to a shuffled queue at random places in the shuffle order. That is
 * right for an item the user adds, and wrong in two places that put a whole queue back:
 *
 * - Restoring a saved session appends the queue to an empty player, so the order the user was
 *   listening in is lost (Previous no longer goes back to what was just played, and what plays
 *   next is new).
 * - Rebuilding the queue to drop items (the cleanup when the server changes) re-adds the
 *   survivors, which would shuffle them again.
 *
 * In both cases the order is known, so it is handed to the player as it is. An order is only
 * applied to the queue it was recorded for (see [queueFingerprint]); anything else is refused
 * and the player keeps its own order.
 */

/** How long an order waits for its queue to reach the player before it is dropped. */
internal const val PENDING_SHUFFLE_ORDER_TIMEOUT_MS = 3_000L

private const val FNV_OFFSET_BASIS = -3750763034362895579L // 0xcbf29ce484222325
private const val FNV_PRIME = 1099511628211L
private const val ID_SEPARATOR = 0x1F

/**
 * Identity of a logical queue: the ids of its items, in queue order. Two queues have the same
 * fingerprint only if they hold the same ids in the same order (up to a 64-bit hash collision).
 */
internal fun queueFingerprint(ids: List<String>): Long {
    var hash = FNV_OFFSET_BASIS
    for (id in ids) {
        for (char in id) hash = (hash xor char.code.toLong()) * FNV_PRIME
        // A separator so that ["ab", "c"] and ["a", "bc"] differ
        hash = (hash xor ID_SEPARATOR.toLong()) * FNV_PRIME
    }
    return hash
}

/**
 * Whether [order] may be applied to the queue made of [queueIds]: a complete permutation of the
 * queue's positions (each position exactly once), recorded for this very queue ([fingerprint]).
 */
internal fun isValidShuffleOrder(order: IntArray?, queueIds: List<String>, fingerprint: Long?): Boolean {
    if (order == null || fingerprint == null) return false
    if (order.isEmpty() || order.size != queueIds.size) return false
    if (queueFingerprint(queueIds) != fingerprint) return false
    val seen = BooleanArray(order.size)
    for (position in order) {
        if (position !in order.indices || seen[position]) return false
        seen[position] = true
    }
    return true
}

/**
 * The play order after the positions in [removed] were taken out of a queue of [queueSize] items
 * whose survivors keep their relative order in the queue: the survivors of [orderBefore], in the
 * same relative play order, numbered by their new queue position.
 */
internal fun survivingShuffleOrder(orderBefore: IntArray, removed: Set<Int>, queueSize: Int): IntArray {
    val newPosition = IntArray(queueSize) { -1 }
    var next = 0
    for (position in 0 until queueSize) if (position !in removed) newPosition[position] = next++
    val order = IntArray(next)
    var filled = 0
    for (position in orderBefore) {
        val moved = if (position in 0 until queueSize) newPosition[position] else -1
        if (moved != -1) order[filled++] = moved
    }
    return if (filled == next) order else IntArray(0)
}

/** The queue positions of this timeline in play order while Shuffle is on, or null if it has none. */
internal fun Timeline.shuffledWindowOrder(): IntArray? {
    val count = windowCount
    if (count == 0) return null
    val order = IntArray(count)
    var filled = 0
    var window = getFirstWindowIndex(true)
    while (window != C.INDEX_UNSET && filled < count) {
        order[filled++] = window
        window = getNextWindowIndex(window, Player.REPEAT_MODE_OFF, true)
    }
    return if (filled == count) order else null
}

/** The ids of this timeline's items in queue order. */
internal fun Timeline.windowMediaIds(): List<String> {
    val window = Timeline.Window()
    return List(windowCount) { getWindow(it, window).mediaItem.mediaId }
}

/**
 * The order carried by [event] if it is a valid order for the queue [timeline] holds now, else
 * null. A null result means "not (yet) applicable": the player keeps its own order.
 */
internal fun explicitShuffleOrder(event: RxBus.ShufflePlay, timeline: Timeline): IntArray? {
    val order = event.order ?: return null
    return if (isValidShuffleOrder(order, timeline.windowMediaIds(), event.orderFingerprint)) order else null
}

/**
 * An explicit order that arrived before the queue it is for. The controller's changes reach the player
 * a moment after they were made (a device log showed "order of 500, queue of 0" when the order was
 * handled right after the queue was added), so the player may still hold the queue as it was. The
 * order is held until the player holds exactly the queue it was recorded for, checked at every
 * timeline change, and is then handed out once. A newer event, [clear] or the caller's time limit
 * drops it, so an order is never applied to a queue that has moved on to something else.
 */
internal class PendingShuffleOrder {
    private var event: RxBus.ShufflePlay? = null

    val isHolding: Boolean get() = event != null

    fun hold(event: RxBus.ShufflePlay) {
        this.event = event
    }

    fun clear() {
        event = null
    }

    /** The held order if [timeline] is the queue it is for (and it is then no longer held), else null. */
    fun take(timeline: Timeline): IntArray? {
        val held = event ?: return null
        val order = explicitShuffleOrder(held, timeline) ?: return null
        event = null
        return order
    }
}
