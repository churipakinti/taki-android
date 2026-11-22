/*
 * ExistingFileIndex.kt
 * Copyright (C) 2009-2026 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */

package org.moire.ultrasonic.util

import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * Answers "does any of these files exist" for many files in few directories, by listing each
 * directory once instead of asking the filesystem about every candidate name.
 *
 * It exists because a queue of N tracks needs about 10 existence checks per missing track (every
 * alternate extension, for the complete and for the pinned file), each a filesystem call of tens of
 * microseconds, while the tracks of an album share one directory that lists in well under a
 * millisecond. Measured on a Pixel 7: 1,000 tracks cost 240 to 423 ms of checks, their 84 album
 * directories 2 to 4 ms of listings (docs/technical/TAKI_QUEUE_SCALABILITY.md, section 12).
 *
 * **Equivalence with `File.exists()`.** A name that is in the listing exists. A name that no listed
 * name resembles does not exist, whatever the filesystem folds. Only a name that resembles a listed
 * one without being it is ambiguous, and that case is answered by asking the filesystem about that one
 * file, so the answer is the one `File.exists()` gives. Nothing is assumed about the storage.
 *
 * "Resembles" is deliberately coarse, see [key]: filesystems differ in what they treat as the same
 * name (case only; case and Unicode normalization form, which the Pixel 7's emulated storage does:
 * `File("café.mp3").exists()` is true for a file stored with the accent decomposed; full Unicode
 * case folding on casefold-enabled ext4 and f2fs). A lowercase comparison alone is not enough.
 *
 * A directory that does not exist holds nothing. A directory that exists but cannot be listed (no
 * permission, an I/O error) is answered one file at a time, as before.
 *
 * An instance holds the listings it has taken and never refreshes them, so it is meant to live for
 * one operation (one queue cleanup), not to be kept: a file created or deleted after its directory
 * was listed is not seen. The individual checks it replaces have the same window between the check
 * and the use of its answer.
 */
internal class ExistingFileIndex(private val probe: Probe = JavaFileProbe) {

    internal sealed interface Listing {
        /** The directory does not exist (or is not a directory): nothing can exist in it. */
        object Absent : Listing

        /** The directory exists but could not be read: only individual checks can tell. */
        object Unreadable : Listing

        /** The names in the directory. */
        class Names(val exact: Set<String>) : Listing {
            val keys: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
                exact.mapTo(HashSet(exact.size * 2)) { key(it) }
            }
        }
    }

    /** The filesystem operations needed, so that both kinds of filesystem can be exercised in tests. */
    internal interface Probe {
        fun list(dir: String): Listing
        fun exists(path: String): Boolean
    }

    private val listings = HashMap<String, Listing>()

    /** Number of directories listed so far (each is listed once). */
    val directoriesListed: Int get() = listings.size

    /** Whether any file called one of [names] exists in [dir]. */
    fun anyExists(dir: String, names: List<String>): Boolean =
        when (val listing = listings.getOrPut(dir) { probe.list(dir) }) {
            Listing.Absent -> false
            Listing.Unreadable -> names.any { probe.exists("$dir/$it") }
            is Listing.Names -> names.any { name ->
                name in listing.exact || (key(name) in listing.keys && probe.exists("$dir/$name"))
            }
        }

    internal companion object {
        /**
         * A key that is the same for any two names a filesystem could treat as the same file, and that
         * may also be the same for names it does not (which only costs one individual check).
         *
         * Names of plain ASCII are lowercased. Others are decomposed (so that the composed and the
         * decomposed spelling of an accent agree, and compatibility forms such as ligatures and the
         * Kelvin sign reduce to their letters), stripped of combining marks and invisible format
         * characters (so accents and ignorable code points cannot make two spellings differ), and
         * case folded the way full folding does it, by going up and down (so that "ß" meets "SS" and
         * a final sigma meets the ordinary one).
         */
        fun key(name: String): String {
            if (isAscii(name)) return name.lowercase(Locale.ROOT)
            val decomposed = Normalizer.normalize(name, Normalizer.Form.NFKD)
            val kept = StringBuilder(decomposed.length)
            decomposed.codePoints().forEach { cp ->
                when (Character.getType(cp).toByte()) {
                    Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK,
                    Character.ENCLOSING_MARK, Character.FORMAT -> Unit
                    else -> kept.appendCodePoint(cp)
                }
            }
            return kept.toString().uppercase(Locale.ROOT).lowercase(Locale.ROOT)
        }

        private fun isAscii(name: String): Boolean {
            for (i in 0 until name.length) if (name[i].code >= ASCII_LIMIT) return false
            return true
        }

        private const val ASCII_LIMIT = 0x80
    }
}

/** [ExistingFileIndex.Probe] over `java.io.File`, the plain (non Storage Access Framework) backend. */
internal object JavaFileProbe : ExistingFileIndex.Probe {
    override fun list(dir: String): ExistingFileIndex.Listing {
        val directory = File(dir)
        val names = directory.list()
        return when {
            names != null -> ExistingFileIndex.Listing.Names(names.toHashSet())
            !directory.exists() || !directory.isDirectory -> ExistingFileIndex.Listing.Absent
            else -> ExistingFileIndex.Listing.Unreadable
        }
    }

    override fun exists(path: String): Boolean = File(path).exists()
}
