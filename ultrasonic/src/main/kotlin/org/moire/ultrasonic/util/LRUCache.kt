/*
 * LRUCache.kt
 * Copyright (C) 2009-2021 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */
package org.moire.ultrasonic.util

import java.lang.ref.SoftReference

/**
 * A cache that deletes the least-recently-used items once [capacity] is exceeded.
 *
 * Values are held through [SoftReference]s, so the garbage collector may reclaim them under
 * memory pressure; such an entry still occupies its slot (and counts as a recent use when it is
 * read) but [get] returns null for it. Recency is the real order of the calls to [get] and [put]
 * (an access-ordered [LinkedHashMap]), so eviction is O(1) and strictly least-recently-used.
 *
 * Every operation is synchronized on the cache, including [clear] and [size]. Reads mutate the
 * recency order, so they need the same lock as writes.
 */
class LRUCache<K, V>(val capacity: Int) {
    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val map = object : LinkedHashMap<K, SoftReference<V>>(capacity, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, SoftReference<V>>): Boolean =
            size > capacity
    }

    /** The value stored for [key], or null if there is none or the garbage collector reclaimed it. */
    @Synchronized
    operator fun get(key: K): V? = map[key]?.get()

    /**
     * Stores [value] for [key] as the most recently used entry. Replacing an existing key never
     * evicts another entry; adding a new key to a full cache evicts the least recently used one.
     */
    @Synchronized
    fun put(key: K, value: V) {
        map[key] = SoftReference(value)
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    /** Number of entries held, including those whose value was reclaimed. */
    val size: Int
        @Synchronized get() = map.size

    /** The keys from least to most recently used. For tests. */
    @Synchronized
    internal fun keysOldestFirst(): List<K> = map.keys.toList()

    private companion object {
        const val LOAD_FACTOR = 0.75f
    }
}
