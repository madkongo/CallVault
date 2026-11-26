/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.WaitingRecordings
import java.io.File

/**
 * What the Home card shows and does for raws awaiting the user (G02-E §5e). Every action runs off the main thread, under the raw's
 * repair lock (a raw the worker holds is left alone), and each one is a user's tap: the only way a kept raw is ever deleted.
 */
object UnrepairedRecordings {

    data class Entry(val raw: File, val name: String, val state: String)

    /** The waiting raws awaiting the user. Blocking (reads notes): call off the main thread. */
    fun state(context: Context): List<Entry> = WaitingRecordings.files(context).mapNotNull { raw ->
        val f = RepairState.fields(raw) ?: return@mapNotNull null
        val state = f[RepairState.KEY]?.takeIf { RepairState.isAwaitingUser(it) } ?: return@mapNotNull null
        Entry(raw, f["name"] ?: raw.name, state)
    }.sortedBy { it.raw.lastModified() }

    /** "Try again": the attempts start over and the raw is pending again. */
    fun retry(context: Context, raw: File): Boolean = locked(context, raw, "try again") {
        val ok = RepairState.update(raw, mapOf(
            RepairState.KEY to RepairState.PENDING, RepairState.KEY_ATTEMPTS to null, RepairState.KEY_STOPS to null,
            RepairState.KEY_CALL_CANCELS to null,
        ))
        if (ok) CutOffRepairWorker.kick(context)
        ok
    }

    /**
     * "Sounds right" (D17, D5): the user listened to the published repaired copy; only now does the private raw go. Refused unless a
     * repaired copy was recorded as published (`repaired=`).
     */
    fun soundsRight(context: Context, raw: File): Boolean = locked(context, raw, "sounds right") {
        val f = RepairState.fields(raw) ?: return@locked false
        val state = f[RepairState.KEY]
        if ((state != RepairState.UNVERIFIED && state != RepairState.PARTIAL) || f[RepairPublish.KEY_REPAIRED].isNullOrBlank()) return@locked false
        val removed = RepairState.deleteRaw(raw)
        CallEndLog.record(context, "repair: ${CallEndLog.safeName(raw.name)} the user confirmed the repaired copy; the raw file ${if (removed) "was removed" else "could not be removed"}")
        removed
    }

    /**
     * "Save raw file anyway" (D6, D18, D19): copies exactly one raw into the folder as `<base> (not playable).<ext>`, with its journal
     * beside it, and catalogues it. It never deletes: the private raw stays (state `saved_raw`), so "Try again" still works.
     */
    suspend fun saveRaw(context: Context, raw: File): Boolean = locked(context, raw, "save raw") {
        val f = RepairState.fields(raw) ?: return@locked false
        val name = f["name"] ?: return@locked false
        val mime = f["mime"] ?: return@locked false
        val folder = AppPreferences(context).getRecordingFolderUri() ?: return@locked false
        val target = notPlayableName(name)
        val uri = SafHelper.publishStagedRecording(context, folder, target, mime, raw) ?: run {
            CallEndLog.record(context, "repair: saving the raw file ${CallEndLog.safeName(raw.name)} into the folder failed; it stays here")
            return@locked false
        }
        val journal = AacJournal.fileFor(raw)
        if (journal.isFile) SafHelper.publishStagedRecording(context, folder, target + AacJournal.SUFFIX, "application/octet-stream", journal)
        RecordingCatalog.recordLocal(context, target, uri, raw.length(), f["started"]?.toLongOrNull() ?: raw.lastModified())
        RepairState.update(raw, mapOf(RepairState.KEY to RepairState.SAVED_RAW))
        CallEndLog.record(context, "repair: ${CallEndLog.safeName(raw.name)} saved into the folder as not playable, at the user's tap; the private raw file is kept")
        true
    }

    /** `call.m4a` → `call (not playable).m4a`. */
    fun notPlayableName(name: String): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: return "$name (not playable)"
        return name.substring(0, dot) + " (not playable)" + name.substring(dot)
    }

    private inline fun locked(context: Context, raw: File, what: String, block: () -> Boolean): Boolean {
        if (!RepairLocks.tryLock(raw)) {
            CallEndLog.record(context, "repair: ${CallEndLog.safeName(raw.name)} busy (a repair holds it); \"$what\" not done, try again shortly")
            return false
        }
        return try { block() } finally { RepairLocks.unlock(raw) }
    }
}
