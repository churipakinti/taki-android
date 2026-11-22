/*
 * DownloadedFilesEquivalenceTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.service

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.text.Normalizer
import java.util.Random
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.util.AbstractFile
import org.moire.ultrasonic.util.FileUtil
import org.moire.ultrasonic.util.FileUtil.getCompleteFile
import org.moire.ultrasonic.util.FileUtil.getPartialFile
import org.moire.ultrasonic.util.FileUtil.getPinnedFile
import org.moire.ultrasonic.util.JavaFile
import org.moire.ultrasonic.util.MediaItemConverter
import org.moire.ultrasonic.util.ResettableLazy
import org.moire.ultrasonic.util.Storage
import org.moire.ultrasonic.util.toMediaItem
import org.moire.ultrasonic.util.toTrack
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Change 3 - [DownloadService.areDownloaded] must answer exactly what [DownloadService.getDownloadState] answers
 * (DONE or PINNED), for every kind of file a download can leave behind, while listing each directory once.
 *
 * The files are real, in a temporary directory used as the media root, so the host's own filesystem semantics
 * (case folding on Windows and macOS, case sensitivity on Linux) are part of what is compared: whatever
 * `File.exists()` says here, the batch answer has to say too.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class DownloadedFilesEquivalenceTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var root: File

    @Before
    fun setUp() {
        RobolectricUAppContext.install()
        root = temporary.newFolder("music")
        installRoot(JavaFile(null, root))
        drainDownloadServiceState()
    }

    @After
    fun tearDown() {
        drainDownloadServiceState()
        Storage.reset()
        MediaItemConverter.mediaItemCache.clear()
        MediaItemConverter.trackCache.clear()
    }

    private enum class OnDisk {
        NOTHING_DIRECTORY_EXISTS,
        NOTHING_NO_DIRECTORY,
        COMPLETE,
        COMPLETE_ALTERNATE_EXTENSION,
        PINNED,
        PINNED_ALTERNATE_EXTENSION,
        PARTIAL_ONLY,
        COMPLETE_UPPER_CASE,
        PINNED_UPPER_CASE,
        COMPLETE_DECOMPOSED_UNICODE,
        SIMILAR_NAME,
        COMPLETE_BUT_FAILED
    }

    private val alternates = listOf("opus", "ogg", "mp3", "m4a")

    private fun track(i: Int, random: Random): Track {
        val titles = listOf("Song $i", "Café – Ünïcode $i", "Ça ira (live) $i", "日本語 $i", "Track: $i / Part")
        val suffix = listOf("mp3", "flac", "opus", "m4a", "ogg")[random.nextInt(5)]
        val withPath = random.nextBoolean()
        val artist = "Artist ${i / 40}"
        val album = "Album ${i / 8}"
        return Track(
            id = "t$i",
            title = titles[random.nextInt(titles.size)],
            artist = artist,
            album = album,
            suffix = suffix,
            transcodedSuffix = if (random.nextInt(4) == 0) "mp3" else null,
            track = if (random.nextBoolean()) random.nextInt(30) + 1 else null,
            path = if (withPath) "$artist/$album/${i % 8 + 1} - Song $i.$suffix" else null,
            isDirectory = false
        )
    }

    private fun write(path: String) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeText("x")
    }

    private fun withExtension(path: String, ext: String) = FileUtil.withExtension(path, ext)

    private fun upperCaseName(path: String): String =
        path.substringBeforeLast('/') + "/" + path.substringAfterLast('/').uppercase()

    private fun create(track: Track, state: OnDisk, random: Random) {
        val pinned = track.getPinnedFile()
        val complete = track.getCompleteFile()
        val alternate = alternates[random.nextInt(alternates.size)]
        when (state) {
            OnDisk.NOTHING_DIRECTORY_EXISTS -> File(pinned).parentFile?.mkdirs()
            OnDisk.NOTHING_NO_DIRECTORY -> Unit
            OnDisk.COMPLETE -> write(complete)
            OnDisk.COMPLETE_ALTERNATE_EXTENSION -> write(withExtension(complete, alternate))
            OnDisk.PINNED -> write(pinned)
            OnDisk.PINNED_ALTERNATE_EXTENSION -> write(withExtension(pinned, alternate))
            OnDisk.PARTIAL_ONLY -> write(track.getPartialFile())
            OnDisk.COMPLETE_UPPER_CASE -> write(upperCaseName(complete))
            OnDisk.PINNED_UPPER_CASE -> write(upperCaseName(pinned))
            OnDisk.COMPLETE_DECOMPOSED_UNICODE -> write(
                complete.substringBeforeLast('/') + "/" +
                    Normalizer.normalize(complete.substringAfterLast('/'), Normalizer.Form.NFD)
            )
            OnDisk.SIMILAR_NAME -> write(pinned.substringBeforeLast('/') + "/x" + pinned.substringAfterLast('/'))
            OnDisk.COMPLETE_BUT_FAILED -> {
                write(complete)
                failed(track)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun failed(track: Track) {
        val field = DownloadService::class.java.getDeclaredField("failedList").apply { isAccessible = true }
        (field.get(null) as MutableMap<String, DownloadableTrack>)[track.id] = mock()
    }

    private fun isFinished(state: DownloadState) = state == DownloadState.DONE || state == DownloadState.PINNED

    private fun assertEquivalent(tracks: List<Track>) {
        val expected = tracks.map { isFinished(DownloadService.getDownloadState(it)) }
        val actual = DownloadService.areDownloaded(tracks)
        assertEquals(tracks.size, actual.size)
        val mismatches = tracks.indices.filter { expected[it] != actual[it] }.map {
            "${tracks[it].id} expected=${expected[it]} actual=${actual[it]} pinned=${tracks[it].getPinnedFile()}"
        }
        assertEquals("batch answers differ from getDownloadState: $mismatches", emptyList<String>(), mismatches)
    }

    @Test
    fun `a large mixed collection of files is classified exactly as getDownloadState does`() {
        val random = Random(20261121)
        val states = OnDisk.values()
        val tracks = List(600) { track(it, random) }
        // The same states in a fixed spread, so that every kind is present many times
        tracks.forEachIndexed { i, t -> create(t, states[i % states.size], random) }

        assertEquivalent(tracks)

        val answers = DownloadService.areDownloaded(tracks)
        assertTrue("some tracks are downloaded", answers.count { it } > 100)
        assertTrue("some tracks are not", answers.count { !it } > 100)
    }

    @Test
    fun `every kind of file is classified like getDownloadState on its own`() {
        val random = Random(7)
        for (state in OnDisk.values()) {
            val tracks = List(24) { track(1000 + it + state.ordinal * 100, random) }
            tracks.forEach { create(it, state, random) }
            assertEquivalent(tracks)
        }
    }

    @Test
    fun `finished downloads are recognized, partial and similar names are not`() {
        val random = Random(11)
        fun answer(state: OnDisk): Boolean {
            val t = track(5000 + state.ordinal, random)
            create(t, state, random)
            return DownloadService.areDownloaded(listOf(t)).single()
        }

        assertTrue(answer(OnDisk.COMPLETE))
        assertTrue(answer(OnDisk.COMPLETE_ALTERNATE_EXTENSION))
        assertTrue(answer(OnDisk.PINNED))
        assertTrue(answer(OnDisk.PINNED_ALTERNATE_EXTENSION))
        assertEquals(false, answer(OnDisk.PARTIAL_ONLY))
        assertEquals(false, answer(OnDisk.SIMILAR_NAME))
        assertEquals(false, answer(OnDisk.NOTHING_DIRECTORY_EXISTS))
        assertEquals(false, answer(OnDisk.NOTHING_NO_DIRECTORY))
        assertEquals("a failed download is not a finished one, whatever is on disk", false, answer(OnDisk.COMPLETE_BUT_FAILED))
    }

    @Test
    fun `the generated candidate names are those of fileVariants`() {
        val names = listOf(
            "01-Song.mp3", "01-Song.MP3", "x.complete.mp3", "a.b.c.OGG", "trailing.", ".hidden.opus", "Ünï cödé.M4A",
            "日本語.flac", "a.opus", "a.ogg", "a.m4a", "weird name (live) [x].Opus", "dots...many.mp3", "A.Complete.Mp3"
        )
        for (name in names) {
            assertEquals(
                name,
                FileUtil.fileVariants(FileUtil.getCompleteFile(name)) + FileUtil.fileVariants(name),
                FileUtil.downloadFileNames(name)
            )
        }
    }

    @Test
    fun `tracks that share an album directory are all answered from one listing`() {
        val random = Random(3)
        val tracks = List(12) { Track(
            id = "s$it",
            title = "Same album $it",
            artist = "One Artist",
            album = "One Album",
            suffix = "mp3",
            track = it + 1,
            isDirectory = false
        ) }
        tracks.filterIndexed { i, _ -> i % 3 != 0 }.forEach { create(it, OnDisk.COMPLETE, random) }

        assertEquivalent(tracks)
        assertEquals(listOf(false, true, true, false, true, true, false, true, true, false, true, true),
            DownloadService.areDownloaded(tracks))
    }

    @Test
    fun `an empty list and a track in the root directory are handled`() {
        assertEquals(emptyList<Boolean>(), DownloadService.areDownloaded(emptyList()))

        val rootTrack = Track(id = "r1", title = "Root file", suffix = "mp3", path = "Root file.mp3", isDirectory = false)
        write(rootTrack.getCompleteFile())
        assertEquivalent(listOf(rootTrack))
    }

    @Test
    fun `an offline track whose id is its path is classified like getDownloadState`() {
        val path = File(root, "Artist/Album").also { it.mkdirs() }
        val pinned = File(path, "01-Offline.mp3").also { it.writeText("x") }
        val t = Track(
            id = pinned.path.replace('\\', '/'),
            title = "Offline",
            artist = "Artist",
            album = "Album",
            suffix = "mp3",
            track = 1,
            path = "Artist/Album/01-Offline.mp3",
            isDirectory = false
        )

        assertEquivalent(listOf(t))
    }

    @Test
    fun `a storage that is not java io is asked track by track as before`() {
        val present = mutableSetOf<String>()
        val other: AbstractFile = mock {
            on { path } doReturn root.path.replace('\\', '/')
            on { isPathExists(any()) } doAnswer { present.contains(it.arguments[0] as String) }
        }
        installRoot(other)
        val random = Random(5)
        val tracks = List(20) { track(9000 + it, random) }
        tracks.filterIndexed { i, _ -> i % 2 == 0 }.forEach { present += it.getCompleteFile() }
        tracks.filterIndexed { i, _ -> i % 5 == 1 }.forEach { present += it.getPinnedFile() }

        assertEquivalent(tracks)
        assertTrue(DownloadService.areDownloaded(tracks).count { it } >= 10)
    }

    @Test
    fun `files that disappear during a cleanup do not break the answers`() {
        val random = Random(9)
        val tracks = List(40) { track(7000 + it, random) }
        tracks.forEach { create(it, OnDisk.COMPLETE, random) }

        val answers = DownloadService.areDownloaded(tracks)
        tracks.forEach { File(it.getCompleteFile()).delete() } // gone right after the check

        assertTrue("the answers are those of the moment of the listing", answers.all { it })
        assertTrue("the next operation sees the change", DownloadService.areDownloaded(tracks).none { it })
    }

    // --- the queue cleanup, end to end -----------------------------------------------------------------------

    @Test
    fun `the cleanup keeps downloaded tracks and the playing track, whatever the extension of the files`() {
        val manager = MediaPlayerManager(mock(), mock())
        val player = FakeMedia3Player(Looper.getMainLooper())
        manager.setPrivateField("controller", player)
        player.addListener(manager.getPrivateField("listeners") as androidx.media3.common.Player.Listener)

        val random = Random(1)
        val tracks = List(12) { i ->
            Track(
                id = "q$i",
                title = "Queue song $i",
                artist = "Queue Artist",
                album = "Album ${i / 4}",
                suffix = "mp3",
                track = i % 4 + 1,
                isDirectory = false
            )
        }
        val items: List<MediaItem> = tracks.map { it.toMediaItem(it.id) { 0 } }
        val converted = items.map { it.toTrack() }
        val downloaded = setOf(0, 2, 3, 7, 9, 11)
        downloaded.forEach { i ->
            when (i % 3) {
                0 -> write(converted[i].getCompleteFile())
                1 -> write(converted[i].getPinnedFile())
                else -> write(withExtension(converted[i].getCompleteFile(), alternates[random.nextInt(4)]))
            }
        }
        val current = 5 // streamed, not downloaded: must be kept (issue #2)
        player.setMediaItems(items, current, 0L)
        shadowOf(Looper.getMainLooper()).idle()

        manager.removeIncompleteTracksFromPlaylist()
        shadowOf(Looper.getMainLooper()).idle()

        val expected = tracks.indices.filter { it in downloaded || it == current }.map { "q$it" }
        assertEquals(expected, (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
        assertEquals("q$current", player.currentMediaItem?.mediaId)
    }

    // --- helpers --------------------------------------------------------------------------------------------

    private fun installRoot(media: AbstractFile) {
        val lazyRefField = ResettableLazy::class.java.getDeclaredField("lazyRef").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val ref = lazyRefField.get(Storage.mediaRoot) as AtomicReference<Lazy<AbstractFile>>
        ref.set(lazyOf(media))
    }

    private fun drainDownloadServiceState() {
        listOf("downloadQueue", "activeDownloads", "failedList").forEach { name ->
            val field = DownloadService::class.java.getDeclaredField(name).apply { isAccessible = true }
            when (val value = field.get(null)) {
                is MutableCollection<*> -> value.clear()
                is MutableMap<*, *> -> value.clear()
            }
        }
    }
}
