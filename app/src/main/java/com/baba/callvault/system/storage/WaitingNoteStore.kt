/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The one writer of staging and waiting notes above G02-E's atomic primitive (G16 §2.2, N2-046).
 *
 * - Every read-modify-write of one note runs under ONE monitor per canonical note path, so two writers (a rename at call end and
 *   the orphan-stop mark, the repair worker and the publisher) can never lose each other's change.
 * - The monitor covers only private file I/O: no provider call, no binder, no wait. Lock order: [WaitingRecordings]' names lock,
 *   then this one; G02-E's `RepairLocks`, then this one. Nothing here takes another lock.
 * - The text goes through [StagingNote.writeAtomically] (temp, optional fsync, rename): no second atomic-write body here.
 *   Unknown keys travel through [StagingNote.fields] / [StagingNote.extra]: no second key format either.
 * - [durable] is the caller's: `true` only inside WorkManager workers no call waits on; every call-start, stop, mic-heal and in-call
 *   writer passes `false`, and its fsync follows on [NoteSync]'s thread (G16 r3 N8, guard `NoDurableOnCallPathsTest`).
 */
object WaitingNoteStore {

    private val locks = ConcurrentHashMap<String, Any>()

    private fun key(noteFile: File): String = runCatching { noteFile.canonicalPath }.getOrDefault(noteFile.absolutePath)

    /** The monitor of [noteFile]'s path; held only for a read-modify-write of that note. */
    internal fun lockFor(noteFile: File): Any = locks.computeIfAbsent(key(noteFile)) { Any() }

    /** Forgets [recording]'s monitor once its note is deleted (round 2, Kotlin L5: the map never grows for ever). */
    fun forget(recording: File) {
        locks.remove(key(StagingNote.fileFor(recording)))
    }

    /** The note's text, or null when there is none or it cannot be read. */
    fun read(recording: File): String? =
        runCatching { StagingNote.fileFor(recording).readText() }.getOrNull() // a missing note throws: none

    /**
     * Reads the note beside [recording] (null when there is none), applies [change] and writes its result atomically. A null
     * result writes nothing and returns false. Returns whether the new text is on disk.
     */
    fun update(recording: File, durable: Boolean, syncDelayMs: Long = 0L, change: (current: String?) -> String?): Boolean {
        val noteFile = StagingNote.fileFor(recording)
        val written = synchronized(lockFor(noteFile)) {
            // Round 2, L4: only "no such file" is "no note"; any other read error is UNKNOWN and nothing is written (a change that
            // builds a note from nothing must never overwrite a real note it could not read).
            val current = try {
                noteFile.readText()
            } catch (e: java.io.FileNotFoundException) {
                null
            } catch (e: Exception) {
                return false
            }
            val next = change(current) ?: return false
            // Debug hook: a kill inside the write window. The atomic write means the old note stays (device check of N2-046).
            if (com.baba.callvault.server.DebugFaults.current().has(com.baba.callvault.server.DebugFaults.Fault.G16_NOTE_KILL_AFTER_TRUNCATE)) return false
            StagingNote.writeAtomically(noteFile, next, durable)
        }
        if (written && !durable) NoteSync.later(noteFile, syncDelayMs)
        return written
    }

    /**
     * Applies [changes] (a null value removes the key) to a readable, named note beside [recording], keeping every other line in
     * order. False when there is no such note or the write failed.
     */
    fun updateFields(recording: File, durable: Boolean, changes: Map<String, String?>): Boolean =
        update(recording, durable) { text ->
            val fields = text?.let { StagingNote.fields(it) }?.takeUnless { it["name"].isNullOrBlank() } ?: return@update null
            changes.forEach { (k, v) -> if (v == null) fields.remove(k) else fields[k] = v }
            fields.entries.joinToString("\n") { "${it.key}=${it.value}" }
        }
}
