/*
 * TimeLimitedCacheTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import java.lang.ref.SoftReference
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The expiry and soft-reference behavior of [TimeLimitedCache], which wraps every entry of the
 * converter caches. Pinned because [LRUCache] and the converter caches rely on it unchanged.
 */
class TimeLimitedCacheTest {

    @Test
    fun `a value is returned until it expires`() {
        val cache = TimeLimitedCache<String>(10, TimeUnit.MINUTES)

        cache.set("x")

        assertEquals("x", cache.get())
    }

    @Test
    fun `an expired value reads as a miss and stays gone`() {
        val cache = TimeLimitedCache<String>(1, TimeUnit.MILLISECONDS)
        cache.set("x")

        Thread.sleep(50)

        assertNull(cache.get())
        assertNull("it stays a miss", cache.get())
    }

    @Test
    fun `setting a value again starts a new lifetime`() {
        val cache = TimeLimitedCache<String>(10, TimeUnit.MINUTES)
        cache.set("old", ttl = 1, timeUnit = TimeUnit.MILLISECONDS)
        Thread.sleep(50)
        assertNull(cache.get())

        cache.set("new")

        assertEquals("new", cache.get())
    }

    @Test
    fun `a value the collector reclaimed reads as a miss before it expires`() {
        val cache = TimeLimitedCache<String>(10, TimeUnit.MINUTES)
        cache.set("x")
        val field = TimeLimitedCache::class.java.getDeclaredField("value").apply { isAccessible = true }
        (field.get(cache) as SoftReference<*>).clear()

        assertNull(cache.get())
    }

    @Test
    fun `clear drops the value at once`() {
        val cache = TimeLimitedCache<String>(10, TimeUnit.MINUTES)
        cache.set("x")

        cache.clear()

        assertNull(cache.get())
    }
}
