/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.system.storage.StagingNote
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The repair's state on disk (G02-E §4a, r2 N5): the queue IS the waiting notes; no work request ever carries a path.
 *
 * Keys in a waiting note (kept by every other writer, [StagingNote.extra]): `repair` = `pending` | `failed:<REASON>` | `unverified` |
 * `partial` | `saved_raw`; `repairId`; `attempts`, `stops`, `callCancels`; `saveRaw`; and [RepairPublish]'s publish keys.
 * Every write goes through [update]: one atomic note write (temp, fsync, rename), under the raw's [RepairLocks] lock by the worker.
 */
object RepairState {
    const val KEY = "repair"
    const val PENDING = "pending"
    const val UNVERIFIED = "unverified"
    const val PARTIAL = "partial"
    const val SAVED_RAW = "saved_raw"
    const val FAILED_PREFIX = "failed:"
    const val KEY_ID = "repairId"
    const val KEY_ATTEMPTS = "attempts"
    const val KEY_STOPS = "stops"
    const val KEY_CALL_CANCELS = "callCancels"
    const val KEY_SAVE_RAW = "saveRaw"
    const val KEY_HANDED_OFF = "handedOff"
    const val KEY_NOTICED = "noticed"

    /** A cap of 3 attempts per raw; every 5 call cancels count as one (E6). */
    const val MAX_ATTEMPTS = 3
    const val CALL_CANCELS_PER_ATTEMPT = 5

    fun fields(raw: File): Map<String, String>? =
        StagingNote.fileFor(raw).takeIf { it.exists() }?.let { f -> runCatching { StagingNote.fields(f.readText()) }.getOrNull() }

    fun state(raw: File): String? = fields(raw)?.get(KEY)

    /**
     * Applies [changes] (null removes a key) to the note beside [raw], keeping every other line in order. False when there is no
     * readable note, or it could not be written (nothing changed then).
     */
    fun update(raw: File, changes: Map<String, String?>): Boolean {
        val noteFile = StagingNote.fileFor(raw)
        val current = noteFile.takeIf { it.exists() }?.let { runCatching { StagingNote.fields(it.readText()) }.getOrNull() } ?: return false
        if (current["name"].isNullOrBlank()) return false
        changes.forEach { (k, v) -> if (v == null) current.remove(k) else current[k] = v }
        // The repair worker only, off the call path: durable (fsync), as §5d's crash-safety needs.
        return StagingNote.writeAtomically(noteFile, current.entries.joinToString("\n") { "${it.key}=${it.value}" }, durable = true)
    }

    fun isAwaitingUser(state: String?): Boolean =
        state != null && (state.startsWith(FAILED_PREFIX) || state == UNVERIFIED || state == PARTIAL || state == SAVED_RAW)

    /** Attempts as the cap counts them: real attempts plus one per [CALL_CANCELS_PER_ATTEMPT] call cancels. */
    fun countedAttempts(f: Map<String, String>): Int =
        (f[KEY_ATTEMPTS]?.toIntOrNull() ?: 0) + (f[KEY_CALL_CANCELS]?.toIntOrNull() ?: 0) / CALL_CANCELS_PER_ATTEMPT

    /** Deletes a raw, its note and its journal, the raw first (a raw that could not be deleted keeps its note). */
    fun deleteRaw(raw: File): Boolean {
        if (!StagingNote.deleteWithNote(raw)) return false
        runCatching { AacJournal.fileFor(raw).delete() }
        return true
    }
}

/** One process-wide lock per canonical raw path (D21): the second line behind the single serial worker. */
object RepairLocks {
    private val held = ConcurrentHashMap.newKeySet<String>()

    private fun key(raw: File): String = runCatching { raw.canonicalPath }.getOrDefault(raw.absolutePath)

    /** True when this caller now holds [raw]; false when another repair holds it (a `busy` line, skipped). */
    fun tryLock(raw: File): Boolean = held.add(key(raw))

    fun unlock(raw: File) { held.remove(key(raw)) }

    fun isLocked(raw: File): Boolean = key(raw) in held
}

/** Which raw a worker run takes (r2 N5): the oldest pending one that is not locked and not owned by a live call. */
object RepairQueue {
    fun pending(files: List<File>, state: (File) -> String?, locked: (File) -> Boolean, live: (File) -> Boolean): List<File> =
        files.filter { state(it) == RepairState.PENDING && !locked(it) && !live(it) }.sortedBy { it.lastModified() }
}
