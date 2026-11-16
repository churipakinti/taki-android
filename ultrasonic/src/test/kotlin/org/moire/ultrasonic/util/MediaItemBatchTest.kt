/*
 * MediaItemBatchTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import android.content.res.AssetFileDescriptor
import androidx.media3.common.MediaItem
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.service.RobolectricUAppContext
import org.robolectric.RobolectricTestRunner

/**
 * Queue scalability, step 3 - a list of tracks is converted with one evaluation of the stream
 * bitrate instead of one per track, and produces exactly the items the per-track conversion does.
 *
 * `Settings.maxBitRate` itself cannot be loaded in this module's unit tests, so the bitrate comes
 * from an injected source, which is also what lets the tests count how often it is asked. The
 * real conversion code runs (file path, artwork URI, metadata); only the storage root is a fake.
 */
@RunWith(RobolectricTestRunner::class)
class MediaItemBatchTest {

    private var evaluations = 0
    private val bitrateSource: () -> Int = {
        evaluations++
        BITRATE
    }

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
        installRoot(FakeRoot())
        clearCaches()
    }

    @After
    fun tearDown() {
        clearCaches()
        Storage.reset()
    }

    @Test
    fun `a list is converted with exactly one bitrate evaluation`() {
        for (size in listOf(1, 30, 100, 300)) {
            clearCaches()
            evaluations = 0

            val items = tracks(size).toMediaItems(MediaItemBatch(bitrateSource))

            assertEquals(size, items.size)
            assertEquals("bitrate evaluations for $size tracks", 1, evaluations)
        }
    }

    @Test
    fun `batch conversion produces the same items as converting each track on its own`() {
        val tracks = tracks(40)

        val single = tracks.map { it.toMediaItem(it.id, bitrateSource) }
        assertEquals("one evaluation per track when converted one by one", 40, evaluations)
        clearCaches()
        val batch = tracks.toMediaItems(MediaItemBatch(bitrateSource))

        assertEquals(single.map(::signature), batch.map(::signature))
        // The whole playback contract of an item is its "id|bitrate|path" source.
        assertEquals("t7|$BITRATE|/fake-music/Artist/Album 0/08-Song 7.flac", batch[7].sourceUri())
        assertEquals(batch[7].sourceUri(), batch[7].requestMetadata.mediaUri.toString())
        assertTrue(batch.all { it.sourceUri().split('|')[1] == BITRATE.toString() })
    }

    @Test
    fun `the bitrate is the one in effect when the list is converted`() {
        var current = 128
        val tracks = tracks(3)

        val first = tracks.toMediaItems(MediaItemBatch { current })
        clearCaches()
        current = 320
        val second = tracks.toMediaItems(MediaItemBatch { current })

        assertTrue(first.all { it.sourceUri().split('|')[1] == "128" })
        assertTrue(second.all { it.sourceUri().split('|')[1] == "320" })
    }

    @Test
    fun `a source whose answer changes mid-list cannot produce mixed bitrates`() {
        var answer = 128
        val changing: () -> Int = { answer.also { answer = 320 } }

        val items = tracks(5).toMediaItems(MediaItemBatch(changing))

        assertEquals(listOf("128"), items.map { it.sourceUri().split('|')[1] }.distinct())
    }

    @Test
    fun `cached items are returned as they are and never ask for the bitrate`() {
        val tracks = tracks(20)
        val first = tracks.toMediaItems(MediaItemBatch(bitrateSource))
        evaluations = 0

        val again = tracks.toMediaItems(MediaItemBatch(bitrateSource))

        assertEquals("a fully cached list reads no bitrate, as before", 0, evaluations)
        first.zip(again).forEach { (a, b) -> assertSame(a, b) }
    }

    @Test
    fun `a partly cached list asks once and keeps the cached items untouched`() {
        val tracks = tracks(10)
        val cached = tracks.take(4).toMediaItems(MediaItemBatch { 128 })
        evaluations = 0

        val all = tracks.toMediaItems(MediaItemBatch(bitrateSource))

        assertEquals(1, evaluations)
        cached.zip(all.take(4)).forEach { (a, b) -> assertSame(a, b) }
        assertTrue("cached items keep the bitrate they were built with", all.take(4).all { it.sourceUri().contains("|128|") })
        assertTrue(all.drop(4).all { it.sourceUri().contains("|$BITRATE|") })
    }

    @Test
    fun `custom media ids share the single evaluation`() {
        val batch = MediaItemBatch(bitrateSource)

        val rows = tracks(8).mapIndexed { position, track ->
            batch.convert(track, "playlist|p1|${track.id}|$position")
        }

        assertEquals(1, evaluations)
        assertEquals("playlist|p1|t3|3", rows[3].mediaId)
        // The source still carries the track id, not the browse id.
        assertTrue(rows[3].sourceUri().startsWith("t3|$BITRATE|"))
    }

    @Test
    fun `an empty list converts to nothing and reads no bitrate`() {
        val items = emptyList<Track>().toMediaItems(MediaItemBatch(bitrateSource))

        assertTrue(items.isEmpty())
        assertEquals(0, evaluations)
    }

    // --- Helpers ----------------------------------------------------------------------------------

    private fun tracks(size: Int): List<Track> = List(size) { i ->
        Track(
            id = "t$i",
            title = "Song $i",
            artist = "Artist",
            album = "Album ${i / 12}",
            track = i + 1,
            suffix = "flac",
            path = "Artist/Album ${i / 12}/${i + 1} - Song $i.flac",
            coverArt = "al-${i / 12}",
            duration = 200 + i,
            isDirectory = false
        )
    }

    private fun MediaItem.sourceUri(): String = requestMetadata.mediaUri.toString()

    /** Everything a consumer can observe on an item, flattened for comparison. */
    private fun signature(item: MediaItem): String {
        val metadata = item.mediaMetadata
        val extras = metadata.extras
        return listOf(
            item.mediaId,
            item.sourceUri(),
            item.localConfiguration?.uri,
            metadata.title,
            metadata.artist,
            metadata.albumTitle,
            metadata.artworkUri,
            metadata.trackNumber,
            extras?.keySet()?.sorted()?.joinToString(",") { key -> "$key=${extras.get(key)}" }
        ).joinToString(" ; ")
    }

    private fun clearCaches() {
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
    }

    private fun installRoot(root: AbstractFile) {
        val lazyRefField = ResettableLazy::class.java.getDeclaredField("lazyRef")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val ref = lazyRefField.get(Storage.mediaRoot) as AtomicReference<Lazy<AbstractFile>>
        ref.set(lazyOf(root))
    }

    /** Stands in for [Storage]'s root: the conversion only ever asks it for its path. */
    private class FakeRoot : AbstractFile() {
        override val name = "fake-music"
        override val isDirectory = true
        override val isFile = false
        override val length = 0L
        override val lastModified = 0L
        override val path = "/fake-music"
        override val parent: AbstractFile? = null

        override fun delete(): Boolean = false
        override fun listFiles(): Array<AbstractFile> = emptyArray()
        override fun getFileOutputStream(append: Boolean): OutputStream = throw UnsupportedOperationException()
        override fun getFileInputStream(): InputStream = throw UnsupportedOperationException()
        override fun getDocumentFileDescriptor(openMode: String): AssetFileDescriptor? = null
        override fun getOrCreateFileFromPath(path: String): AbstractFile = this
        override fun isPathExists(path: String): Boolean = false
        override fun getFromPath(path: String): AbstractFile? = null
        override fun createDirsOnPath(path: String) = Unit
        override fun rename(pathFrom: AbstractFile, pathTo: String) = Unit
        override fun compareTo(other: AbstractFile): Int = path.compareTo(other.path)
    }

    private companion object {
        const val BITRATE = 320
    }
}
