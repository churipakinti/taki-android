/*
 * ExistingFileIndexTest.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import java.io.File
import java.text.Normalizer
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Change 3 - [ExistingFileIndex] answers the same as `File.exists()` for many files, by listing each directory
 * once. The filesystem is faked so that both kinds can be exercised on any host: one that distinguishes case and
 * one that folds it (what Android's emulated storage may do). The real filesystem of the test host is covered
 * too, and the end-to-end equivalence with `DownloadService.getDownloadState` in [DownloadedFilesEquivalenceTest].
 */
class ExistingFileIndexTest {

    @get:Rule
    val temporary = TemporaryFolder()

    /** A filesystem of "dir/name" entries that records every call. */
    private class FakeFs(
        files: Set<String>,
        private val foldsCase: Boolean = false,
        private val unicode: Boolean = false,
        private val absent: Set<String> = emptySet(),
        private val unreadable: Set<String> = emptySet()
    ) : ExistingFileIndex.Probe {
        val present: MutableSet<String> = files.toMutableSet()
        val listed = mutableListOf<String>()
        val asked = mutableListOf<String>()

        /**
         * What the filesystem treats as one name: exactly as stored; ASCII case folded (what older emulated
         * storage does); or Unicode canonical equivalence plus full case folding, with ignorable code points
         * dropped (what the Pixel 7's storage does for normalization, and casefold-enabled ext4 and f2fs).
         */
        private fun key(path: String): String = when {
            unicode -> Normalizer.normalize(path, Normalizer.Form.NFD)
                .filter { Character.getType(it).toByte() != Character.FORMAT }
                .uppercase(Locale.ROOT).lowercase(Locale.ROOT)
            foldsCase -> path.map { if (it in 'A'..'Z') it + 32 else it }.joinToString("")
            else -> path
        }

        override fun list(dir: String): ExistingFileIndex.Listing {
            listed += dir
            return when (dir) {
                in absent -> ExistingFileIndex.Listing.Absent
                in unreadable -> ExistingFileIndex.Listing.Unreadable
                else -> ExistingFileIndex.Listing.Names(
                    present.filter { it.substringBeforeLast('/') == dir }.map { it.substringAfterLast('/') }.toSet()
                )
            }
        }

        override fun exists(path: String): Boolean {
            asked += path
            return present.any { key(it) == key(path) }
        }
    }

    private fun index(fs: FakeFs) = ExistingFileIndex(fs)

    @Test
    fun `a listed name exists and costs no individual check`() {
        val fs = FakeFs(setOf("/m/a/01-x.complete.mp3"))

        assertTrue(index(fs).anyExists("/m/a", listOf("01-x.complete.mp3")))
        assertEquals(emptyList<String>(), fs.asked)
    }

    @Test
    fun `a name that is not listed and has no case variant does not exist and costs no individual check`() {
        val fs = FakeFs(setOf("/m/a/01-x.complete.mp3"))

        assertFalse(index(fs).anyExists("/m/a", listOf("01-x.complete.opus", "01-x.opus", "02-y.mp3")))
        assertEquals("a miss is answered from the listing alone", emptyList<String>(), fs.asked)
    }

    @Test
    fun `any of the candidate names is enough`() {
        val fs = FakeFs(setOf("/m/a/01-x.m4a"))

        assertTrue(index(fs).anyExists("/m/a", listOf("01-x.mp3", "01-x.ogg", "01-x.m4a")))
    }

    @Test
    fun `a directory is listed once however many tracks and calls use it`() {
        val fs = FakeFs(setOf("/m/a/01.mp3", "/m/a/02.mp3", "/m/b/01.mp3"))
        val index = index(fs)

        repeat(12) { n -> index.anyExists("/m/a", listOf("%02d.mp3".format(n))) }
        index.anyExists("/m/b", listOf("01.mp3"))
        index.anyExists("/m/a", listOf("01.mp3"))

        assertEquals(listOf("/m/a", "/m/b"), fs.listed)
        assertEquals(2, index.directoriesListed)
    }

    @Test
    fun `a directory that does not exist holds nothing and no file is asked about`() {
        val fs = FakeFs(emptySet(), absent = setOf("/m/gone"))

        assertFalse(index(fs).anyExists("/m/gone", List(10) { "01-x.$it" }))
        assertEquals(emptyList<String>(), fs.asked)
    }

    @Test
    fun `a directory that cannot be listed is answered one file at a time`() {
        val fs = FakeFs(setOf("/m/locked/02-y.opus"), unreadable = setOf("/m/locked"))
        val index = index(fs)

        assertTrue(index.anyExists("/m/locked", listOf("01-x.mp3", "02-y.opus")))
        assertFalse(index.anyExists("/m/locked", listOf("03-z.mp3")))
        assertEquals(listOf("/m/locked/01-x.mp3", "/m/locked/02-y.opus", "/m/locked/03-z.mp3"), fs.asked)
    }

    // --- case -------------------------------------------------------------------------------------------------

    @Test
    fun `a name that differs from a listed one by case alone is asked about, and a case-sensitive filesystem says no`() {
        val fs = FakeFs(setOf("/m/a/01-X.MP3"), foldsCase = false)

        assertFalse(index(fs).anyExists("/m/a", listOf("01-x.mp3")))
        assertEquals("only the ambiguous name was asked", listOf("/m/a/01-x.mp3"), fs.asked)
    }

    @Test
    fun `the same name on a case-folding filesystem exists`() {
        val fs = FakeFs(setOf("/m/a/01-X.MP3"), foldsCase = true)

        assertTrue(index(fs).anyExists("/m/a", listOf("01-x.mp3")))
        assertEquals(listOf("/m/a/01-x.mp3"), fs.asked)
    }

    @Test
    fun `an exact match wins without asking even when another name differs by case`() {
        val fs = FakeFs(setOf("/m/a/01-x.mp3", "/m/a/01-X.MP3"), foldsCase = false)

        assertTrue(index(fs).anyExists("/m/a", listOf("01-x.mp3")))
        assertEquals(emptyList<String>(), fs.asked)
    }

    @Test
    fun `non-ASCII case differences are found too`() {
        val fs = FakeFs(setOf("/m/a/01-ÉCOLE.mp3"), foldsCase = true, unicode = true)

        assertTrue(index(fs).anyExists("/m/a", listOf("01-école.mp3")))
    }

    @Test
    fun `equivalence holds for spellings that only a Unicode-aware filesystem treats as the same`() {
        val stored = listOf(
            "café.mp3", "café-b.mp3", "straße.mp3", "σας.mp3", "ﬁle.mp3", "K-kelvin.mp3",
            "a­b.mp3", "İstanbul.mp3", "ǆ-dz.mp3", "plain.mp3", "Ünïcode.OGG"
        )
        val asked = stored.flatMap { name ->
            listOf(
                name,
                Normalizer.normalize(name, Normalizer.Form.NFC),
                Normalizer.normalize(name, Normalizer.Form.NFD),
                name.uppercase(Locale.ROOT),
                name.lowercase(Locale.ROOT)
            )
        } + listOf("STRASSE.MP3", "strasse.mp3", "σασ.mp3", "ΣΑΣ.MP3", "file.mp3", "FILE.MP3", "k-kelvin.mp3", "ab.mp3",
            "istanbul.mp3", "i̇stanbul.mp3", "dz-dz.mp3", "unicode.ogg", "nothing.mp3", "café", "cafe.mp3")
        for ((foldsCase, unicode) in listOf(false to false, true to false, true to true)) {
            val fs = FakeFs(stored.map { "/m/d/$it" }.toSet(), foldsCase = foldsCase, unicode = unicode)
            val index = ExistingFileIndex(fs)
            for (name in asked) {
                assertEquals(
                    "ascii fold = $foldsCase, unicode = $unicode, name '${name.map { it.code }}'",
                    fs.exists("/m/d/$name"),
                    index.anyExists("/m/d", listOf(name))
                )
            }
        }
    }

    @Test
    fun `a decomposed accent is found when it is stored composed and the filesystem normalizes`() {
        val stored = Normalizer.normalize("Canción.mp3", Normalizer.Form.NFC)
        val asked = Normalizer.normalize("Canción.mp3", Normalizer.Form.NFD)
        val unicodeFs = FakeFs(setOf("/m/a/$stored"), foldsCase = true, unicode = true)
        val byteFs = FakeFs(setOf("/m/a/$stored"))

        assertTrue(index(unicodeFs).anyExists("/m/a", listOf(asked)))
        assertFalse(index(byteFs).anyExists("/m/a", listOf(asked)))
        assertEquals("the one ambiguous name was asked, nothing else", listOf("/m/a/$asked"), byteFs.asked)
    }

    @Test
    fun `equivalence with the filesystem over many names on both kinds of filesystem`() {
        val stored = listOf("a.mp3", "B.MP3", "c.Opus", "Déjà Vu.m4a", "ÉCOLE.ogg", "x.complete.mp3", "X.PARTIAL.mp3")
        val asked = stored + stored.map { it.uppercase(Locale.ROOT) } + stored.map { it.lowercase(Locale.ROOT) } +
            listOf("nope.mp3", "a.mp3.", "a", "")
        for (foldsCase in listOf(false, true)) {
            val fs = FakeFs(stored.map { "/m/d/$it" }.toSet(), foldsCase = foldsCase)
            val index = ExistingFileIndex(fs)
            for (name in asked) {
                assertEquals(
                    "case folding = $foldsCase, name '$name'",
                    fs.exists("/m/d/$name"),
                    index.anyExists("/m/d", listOf(name))
                )
            }
        }
    }

    // --- the real filesystem of the host ------------------------------------------------------------------------

    @Test
    fun `the java io backend matches File exists for present, missing and case-different names`() {
        val dir = temporary.newFolder("album")
        File(dir, "01-Song.complete.mp3").writeText("x")
        File(dir, "02-Other.OGG").writeText("x")
        val index = ExistingFileIndex()

        for (name in listOf(
            "01-Song.complete.mp3", "01-song.complete.mp3", "01-Song.COMPLETE.MP3", "02-Other.OGG",
            "02-other.ogg", "02-Other.ogg", "03-Missing.mp3", "01-Song.complete.opus"
        )) {
            assertEquals(
                name,
                File(dir, name).exists(),
                index.anyExists(dir.path.replace('\\', '/'), listOf(name))
            )
        }
    }

    @Test
    fun `the java io backend sees a missing directory and a file used as a directory as empty`() {
        val file = temporary.newFile("not-a-directory")
        val index = ExistingFileIndex()

        assertFalse(index.anyExists(temporary.root.path.replace('\\', '/') + "/missing", listOf("a.mp3")))
        assertFalse(index.anyExists(file.path.replace('\\', '/'), listOf("a.mp3")))
        assertTrue(JavaFileProbe.list(temporary.root.path) is ExistingFileIndex.Listing.Names)
        assertTrue(JavaFileProbe.list(temporary.root.path + "/missing") is ExistingFileIndex.Listing.Absent)
        assertTrue(JavaFileProbe.list(file.path) is ExistingFileIndex.Listing.Absent)
    }

    // --- the snapshot -------------------------------------------------------------------------------------------

    @Test
    fun `a listing is a snapshot for the life of one index, a new index sees the change`() {
        val fs = FakeFs(setOf("/m/a/01.mp3"))
        val first = index(fs)
        assertTrue(first.anyExists("/m/a", listOf("01.mp3")))

        fs.present.clear() // the file disappears while the cleanup is running

        assertTrue("the same operation keeps the answer it had", first.anyExists("/m/a", listOf("01.mp3")))
        assertFalse("the next operation sees the change", index(fs).anyExists("/m/a", listOf("01.mp3")))
    }
}
