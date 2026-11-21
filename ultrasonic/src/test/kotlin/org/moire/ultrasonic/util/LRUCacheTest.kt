/*
 * LRUCacheTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import java.lang.ref.SoftReference
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [LRUCache] evicts the entry that was used least recently, in O(1), and never holds more than
 * its capacity. The order is the real order of the calls, so the tests can state it exactly.
 */
class LRUCacheTest {

    private fun cacheOf(capacity: Int, vararg keys: String) =
        LRUCache<String, String>(capacity).also { cache -> keys.forEach { cache.put(it, "v-$it") } }

    // --- Capacity boundaries ------------------------------------------------------------------

    @Test
    fun `a full cache drops only the oldest entry when a new key arrives`() {
        val cache = cacheOf(5, "1", "2", "3", "4", "5")
        assertEquals(5, cache.size)

        cache.put("6", "v-6")

        assertEquals(5, cache.size)
        assertNull(cache["1"])
        assertEquals(listOf("2", "3", "4", "5", "6"), cache.keysOldestFirst())
    }

    @Test
    fun `an entry below capacity is never evicted`() {
        val cache = cacheOf(5, "1", "2", "3", "4")

        assertEquals(4, cache.size)
        assertEquals(listOf("1", "2", "3", "4"), cache.keysOldestFirst())
    }

    @Test
    fun `the boundary holds at the capacity used for queue conversions`() {
        val capacity = MediaItemConverter.CACHE_SIZE
        val cache = LRUCache<String, String>(capacity)

        repeat(capacity) { cache.put("k$it", "v$it") }
        assertEquals("every entry fits", capacity, cache.size)
        assertEquals("v0", cache["k0"])
        assertEquals("v${capacity - 1}", cache["k${capacity - 1}"])

        cache.put("one-more", "v")
        assertEquals("the size never exceeds the capacity", capacity, cache.size)
        assertNull("k1 was the least recently used after k0 was read", cache["k1"])
        assertEquals("v0", cache["k0"])
        assertEquals("v", cache["one-more"])
    }

    @Test
    fun `the cache never grows beyond its capacity however many keys pass through`() {
        val cache = LRUCache<Int, Int>(2_000)

        repeat(100_000) { cache.put(it, it) }

        assertEquals(2_000, cache.size)
        assertEquals((98_000 until 100_000).toList(), cache.keysOldestFirst())
    }

    @Test
    fun `a capacity that is not positive is rejected`() {
        for (bad in listOf(0, -1)) {
            try {
                LRUCache<String, String>(bad)
                fail("capacity $bad should be rejected")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    // --- Recency order ------------------------------------------------------------------------

    @Test
    fun `reading an entry makes it the most recently used`() {
        val cache = cacheOf(3, "a", "b", "c")

        assertEquals("v-a", cache["a"])
        cache.put("d", "v-d")

        assertNull("b was the least recently used", cache["b"])
        assertEquals(listOf("c", "a", "d"), cache.keysOldestFirst())
    }

    @Test
    fun `a miss does not change the order`() {
        val cache = cacheOf(3, "a", "b", "c")

        assertNull(cache["missing"])

        assertEquals(listOf("a", "b", "c"), cache.keysOldestFirst())
    }

    @Test
    fun `eviction follows the call order exactly, with no ties`() {
        // Entries touched in the same millisecond must still be ordered by the order of the calls.
        val capacity = 10
        val cache = LRUCache<Int, Int>(capacity)
        val model = ArrayList<Int>() // least to most recently used
        val random = Random(20261121)

        repeat(20_000) {
            val key = random.nextInt(40)
            if (random.nextBoolean()) {
                cache.put(key, key)
                model.remove(key)
                model.add(key)
                if (model.size > capacity) model.removeAt(0)
            } else {
                val hit = cache[key]
                if (model.remove(key)) model.add(key)
                assertEquals(if (key in model) key else null, hit)
            }
            assertEquals(model, cache.keysOldestFirst())
        }
    }

    // --- Replacement --------------------------------------------------------------------------

    @Test
    fun `replacing a key stores the new value and makes it the newest`() {
        val cache = cacheOf(3, "a", "b", "c")

        cache.put("a", "new")

        assertEquals("new", cache["a"])
        assertEquals(listOf("b", "c", "a"), cache.keysOldestFirst())
    }

    @Test
    fun `replacing a key in a full cache evicts nothing`() {
        val cache = cacheOf(3, "a", "b", "c")

        cache.put("b", "new")

        assertEquals(3, cache.size)
        assertEquals("v-a", cache["a"])
        assertEquals("v-c", cache["c"])
        assertEquals("new", cache["b"])
    }

    // --- Cleared references -------------------------------------------------------------------

    @Test
    fun `an entry whose value was reclaimed reads as a miss but keeps its slot and recency`() {
        val cache = cacheOf(3, "a", "b", "c")
        reclaimValue(cache, "a")

        assertNull("the collector took the value", cache["a"])
        assertEquals("the slot is still held", 3, cache.size)
        assertEquals("the read counted as a use", listOf("b", "c", "a"), cache.keysOldestFirst())

        cache.put("d", "v-d")
        assertNull("b is now the oldest and goes first", cache["b"])
        assertEquals(listOf("c", "a", "d"), cache.keysOldestFirst())
    }

    @Test
    fun `a reclaimed entry can be stored again`() {
        val cache = cacheOf(3, "a")
        reclaimValue(cache, "a")

        cache.put("a", "again")

        assertEquals("again", cache["a"])
        assertEquals(1, cache.size)
    }

    // --- Clear --------------------------------------------------------------------------------

    @Test
    fun `clear removes every entry and the cache is usable afterwards`() {
        val cache = cacheOf(3, "a", "b", "c")

        cache.clear()

        assertEquals(0, cache.size)
        assertNull(cache["a"])
        cache.put("x", "v-x")
        assertEquals(listOf("x"), cache.keysOldestFirst())
    }

    // --- Concurrency --------------------------------------------------------------------------

    @Test
    fun `concurrent reads, writes and clears keep the cache consistent`() {
        val capacity = 100
        val cache = LRUCache<Int, String>(capacity)
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        try {
            repeat(threads) { worker ->
                pool.execute {
                    try {
                        val random = Random(worker.toLong())
                        start.await()
                        repeat(30_000) {
                            val key = random.nextInt(300)
                            when (random.nextInt(20)) {
                                0 -> if (worker == 0) cache.clear()
                                in 1..9 -> cache.put(key, "value-$key")
                                else -> cache[key]?.let { found ->
                                    check(found == "value-$key") { "key $key returned $found" }
                                }
                            }
                            check(cache.size <= capacity) { "size ${cache.size} exceeds $capacity" }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }
            start.countDown()
        } finally {
            pool.shutdown()
        }

        assertTrue("workers did not finish", pool.awaitTermination(60, TimeUnit.SECONDS))
        failure.get()?.let { throw AssertionError("concurrent use failed", it) }
        assertTrue(cache.size <= capacity)
        val keys = cache.keysOldestFirst()
        assertEquals("no key appears twice", keys.size, keys.toSet().size)
        assertEquals(cache.size, keys.size)
    }

    // --- Helpers ------------------------------------------------------------------------------

    /** Stands in for the garbage collector reclaiming the value of [key]. */
    private fun reclaimValue(cache: LRUCache<String, String>, key: String) {
        val field = LRUCache::class.java.getDeclaredField("map").apply { isAccessible = true }
        val entries = field.get(cache) as Map<*, *>
        (entries[key] as SoftReference<*>).clear()
    }
}
