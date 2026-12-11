/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingOrigin
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * The own-publish ledger (G16 §4.2, H1): files CallVault published whose catalog write failed. Without it the next rescan would
 * catalogue such a file as FOUND, which T5 treats as foreign: an own call would then wait for the user's switch before reaching Drive.
 *
 * One line per file, `<sha256(name)> <origin> <uri>`, appended with `O_APPEND` and synced (it runs after the call, off the call path).
 * The origin is carried so [OwnPublishDrain] can retry the very write that failed (the design's line format plus that one field).
 * A name in the ledger is catalogued as UNKNOWN by the rescan and the seed: copied to Drive, never moved or deleted, until the drain's
 * retry upgrades it with its publish URI as the proof ([RecordingOrigin.merge]).
 *
 * Lives in `noBackupFilesDir`: it describes files in the folder, not database rows, so it outlives a recreated recordings.db and is
 * drained into whichever database exists. Main app process only; every access holds [lock].
 */
object OwnPublishLedger {

    private const val FILE = "own_publish.log"
    private val lock = Any()

    /** One ledger line. */
    data class Entry(val nameHash: String, val origin: RecordingOrigin, val uri: String) {
        fun line() = "$nameHash ${origin.name} $uri"
    }

    /** What reading the ledger gave: its entries, and how many lines could not be read (a torn last line after a crash). */
    data class Read(val entries: List<Entry>, val unreadable: Int)

    @androidx.annotation.VisibleForTesting
    internal fun file(context: Context): File = File(context.noBackupFilesDir, FILE)

    /** The ledger's key for [displayName]: never the name itself. */
    fun hashOf(displayName: String): String =
        MessageDigest.getInstance("SHA-256").digest(displayName.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * Appends one entry and syncs it to disk. False when it could not be written (the caller writes the always-on
     * "own write failed and not recorded" line). Never throws.
     */
    fun append(context: Context, displayName: String, origin: RecordingOrigin, uri: String): Boolean = synchronized(lock) {
        try {
            val f = file(context)
            // A torn last line (a crash mid-append) would glue onto this entry and lose both (Kotlin L1): end it first.
            val endsTorn = f.length() > 0L && java.io.RandomAccessFile(f, "r").use { raf -> raf.seek(f.length() - 1); raf.read() != '\n'.code }
            FileOutputStream(f, true).use { out ->
                if (endsTorn) out.write("\n".toByteArray(Charsets.UTF_8))
                out.write((Entry(hashOf(displayName), origin, uri).line() + "\n").toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** The ledger now; null when it exists and cannot be read (UNKNOWN: nothing may be decided from it). */
    fun read(context: Context): Read? = synchronized(lock) {
        val lines = try {
            file(context).readLines(Charsets.UTF_8)
        } catch (e: java.io.FileNotFoundException) {
            return Read(emptyList(), 0) // no ledger yet (or not a file): nothing recorded
        } catch (e: Exception) {
            return null
        }
        var bad = 0
        val entries = lines.filter { it.isNotBlank() }.mapNotNull { line -> parse(line) ?: run { bad++; null } }
        Read(entries, bad)
    }

    /** One line as an [Entry]; null for a line that is not one (torn, garbled). */
    private fun parse(line: String): Entry? {
        val parts = line.split(' ', limit = 3)
        val origin = parts.getOrNull(1)?.let { o -> RecordingOrigin.entries.firstOrNull { it.name == o } }
        return if (parts.size != 3 || parts[0].length != HASH_LENGTH || origin == null || parts[2].isBlank()) null
        else Entry(parts[0], origin, parts[2])
    }

    /** The hashed names in the ledger, for the rescan and the seed; null when the ledger cannot be read. */
    fun hashedNames(context: Context): Set<String>? = read(context)?.entries?.mapTo(HashSet()) { it.nameHash }

    /**
     * Removes [done] (matched by the whole line) and keeps every other entry, by writing a new file and renaming it over the old one.
     * With [dropUnreadable], a line that cannot be read (a torn last line after a crash) goes too: its file then reads as FOUND,
     * which T5 treats as foreign (not uploaded without the switch, never moved), the safe direction; the drain counts it. False when
     * the rewrite failed; the entries then stay and are retried. Never throws.
     */
    fun remove(context: Context, done: Collection<Entry>, dropUnreadable: Boolean = false): Boolean = synchronized(lock) {
        if (done.isEmpty() && !dropUnreadable) return true
        val f = file(context)
        try {
            val lines = try { f.readLines(Charsets.UTF_8) } catch (e: java.io.FileNotFoundException) { return true }
            val drop = done.mapTo(HashSet()) { it.line() }
            val kept = lines.filter { it.isNotBlank() && it !in drop && (!dropUnreadable || parse(it) != null) }
            if (kept.isEmpty()) return f.delete()
            val tmp = File(f.parentFile, "$FILE.tmp")
            FileOutputStream(tmp, false).use { out ->
                out.write(kept.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            tmp.renameTo(f)
        } catch (e: Exception) {
            false
        }
    }

    private const val HASH_LENGTH = 64
}
