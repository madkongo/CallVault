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
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
import java.io.File

/**
 * What the Home card shows and does for raws awaiting the user (G02-E §5e). Every action runs off the main thread, under the raw's
 * repair lock (a raw the worker holds is left alone), and each one is a user's tap: the only way a kept raw is ever deleted.
 */
object UnrepairedRecordings {

    data class Entry(val raw: File, val name: String, val state: String, val bytes: Long = raw.length())

    /** The waiting raws awaiting the user. Blocking (reads notes): call off the main thread. */
    fun state(context: Context): List<Entry> = WaitingRecordings.files(context).mapNotNull { raw ->
        val f = RepairState.fields(raw) ?: return@mapNotNull null
        val state = f[RepairState.KEY]?.takeIf { RepairState.isAwaitingUser(it) } ?: return@mapNotNull null
        Entry(raw, f["name"] ?: raw.name, state)
    }.sortedBy { it.raw.lastModified() }

    /** Over this, the card says how much the kept raws take (decision 2026-11-27): an honest storage line, never a refusal. */
    const val KEPT_NOTICE_BYTES = 1L * 1024 * 1024 * 1024

    /** "Try again": the attempts start over and the raw is pending again. */
    fun retry(context: Context, raw: File): Boolean = locked(context, raw, SafeLine.of(RepairLines.RP_TAP_TRY_AGAIN)) {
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
    fun soundsRight(context: Context, raw: File): Boolean = locked(context, raw, SafeLine.of(RepairLines.RP_TAP_SOUNDS_RIGHT)) {
        val f = RepairState.fields(raw) ?: return@locked false
        val state = f[RepairState.KEY]
        if ((state != RepairState.UNVERIFIED && state != RepairState.PARTIAL) || f[RepairPublish.KEY_REPAIRED].isNullOrBlank()) return@locked false
        val removed = RepairState.deleteRaw(raw)
        CallEndLog.record(
            context,
            SafeLine.of(RepairLines.RP_USER_CONFIRMED_RAW, Arg.recording(raw.name), RepairLog.word(if (removed) RepairLines.RP_RAW_WAS_REMOVED else RepairLines.RP_RAW_COULD_NOT_REMOVE)),
        )
        removed
    }

    /**
     * "Save raw file anyway" (D6, D18, D19): copies exactly one raw into the folder as `<base> (not playable).<ext>` and catalogues it.
     * Idempotent across a double tap or a crash (E1-3): the copy goes through [RepairPublish] under its own note keys
     * (`saveRaw.*`, keyed by a stored id), so a second run adopts or cleans up the first copy, never makes another. It never deletes
     * the private raw (state `saved_raw`, "Try again" still works) and never copies the journal into the user's folder (E1-4).
     */
    suspend fun saveRaw(context: Context, raw: File, folder: android.net.Uri? = AppPreferences(context).getRecordingFolderUri()): Boolean = locked(context, raw, SafeLine.of(RepairLines.RP_TAP_SAVE_RAW)) {
        val f = RepairState.fields(raw) ?: return@locked false
        if (f[RepairState.KEY] == RepairState.SAVED_RAW) return@locked true
        val name = f["name"] ?: return@locked false
        val mime = f["mime"] ?: return@locked false
        val id = f[KEY_SAVE_ID] ?: java.util.UUID.randomUUID().toString().also {
            if (!RepairState.update(raw, mapOf(KEY_SAVE_ID to it))) return@locked false
        }
        val result = (saveRawPublishForTest ?: { r, n, m, i -> RepairFolder.publish(context, folder, r, r, n, m, i, SAVE_RAW_BUDGET_MS, { false }, SAVE_PREFIX) })(
            raw, notPlayableName(name), mime, id,
        )
        if (result !is RepairPublish.Result.Published) {
            CallEndLog.record(context, SafeLine.of(RepairLines.RP_SAVE_RAW_NOT_SETTLED, Arg.recording(raw.name)))
            return@locked false
        }
        if (saveRawPublishForTest == null) RecordingCatalog.recordLocal(context, result.name, android.net.Uri.parse(result.uri), raw.length(), f["started"]?.toLongOrNull() ?: raw.lastModified(), com.baba.callvault.data.recordings.db.RecordingOrigin.REPAIRED)
        RepairState.update(raw, mapOf(RepairState.KEY to RepairState.SAVED_RAW))
        CallEndLog.record(context, SafeLine.of(RepairLines.RP_SAVE_RAW_DONE, Arg.recording(raw.name)))
        true
    }

    const val SAVE_PREFIX = "saveRaw."
    const val KEY_SAVE_ID = "saveRawId"
    private const val SAVE_RAW_BUDGET_MS = 5 * 60_000L

    /** Test seam: the folder publish of "Save raw" (name, mime, id) without SAF. */
    @Volatile internal var saveRawPublishForTest: ((File, String, String, String) -> RepairPublish.Result)? = null

    /** `call.m4a` → `call (not playable).m4a`. */
    fun notPlayableName(name: String): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: return "$name (not playable)"
        return name.substring(0, dot) + " (not playable)" + name.substring(dot)
    }

    private inline fun locked(context: Context, raw: File, what: SafeLine, block: () -> Boolean): Boolean {
        if (!RepairLocks.tryLock(raw)) {
            CallEndLog.record(context, SafeLine.of(RepairLines.RP_TAP_BUSY, Arg.recording(raw.name), Arg.line(what)))
            return false
        }
        return try { block() } finally { RepairLocks.unlock(raw) }
    }
}
