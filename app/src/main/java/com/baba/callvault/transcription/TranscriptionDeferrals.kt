/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import java.util.UUID
import com.baba.callvault.utils.DurablePrefs

/**
 * How many of a work request's retries were deferrals (another run going, a hot phone, a metered network, a
 * summary) rather than real cloud failures. WorkManager's runAttemptCount counts both, and the cloud retry
 * budget ([TranscriptionRouting.mayRetryCloud]) must count only the real ones, or five deferrals would make the
 * next passing cloud error mark the recording FAILED. Written with commit() so a count survives a process kill (checklist 5);
 * both callers are in the worker, which runs off the main thread.
 */
@DurablePrefs(offMain = "TranscriptionWorker.doWork, the kick job and the app-start release thread all run off the main thread")
internal object TranscriptionDeferrals {
    private const val FILE = "cv_transcription_deferrals"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * What a deferral waited for (G10-B r2, H1). A kick restarts a request only when its trigger resolved THIS cause; any
     * other cause keeps WorkManager's back-off (Q35: waiting is not failing, and an unknown never spins).
     */
    enum class Cause {
        /** The run gate refused it: another transcription was running. Resolved by a gate leave. */
        BUSY,
        /** A summary held the cores or the model. Resolved by the heavy-model permit's release. */
        SUMMARY,
        /** The phone was hot (G10-C's thermal listener resolves it; nothing in B does). */
        HOT,
        /** The on-device model is not on the phone. Resolved by a model download that installed it. */
        MODEL_MISSING,
        /** The recordings catalog could not be read. Resolved only by a catalog read that now succeeds. */
        CATALOG_UNREAD,
        /** The transcript store could not be read. Resolved only by a store read that now succeeds. */
        STORE_UNREAD,
        /** Android or WorkManager stopped it (a lost constraint, a kick). Resolved by a new process (app start). */
        SYSTEM_STOP,
        /** A yield (G10-C resolves it). */
        YIELD,
    }

    fun record(context: Context, id: UUID, cause: Cause) {
        val p = prefs(context)
        p.edit().putInt(id.toString(), p.getInt(id.toString(), 0) + 1).putString(CAUSE_PREFIX + id, cause.name).commit()
    }

    /** The cause of [id]'s LAST deferral, or null when none is recorded or it cannot be read (then nothing kicks it). */
    fun lastCause(context: Context, id: UUID): Cause? = runCatching {
        prefs(context).getString(CAUSE_PREFIX + id, null)?.let { c -> Cause.entries.firstOrNull { it.name == c } }
    }.getOrNull()

    fun count(context: Context, id: UUID): Int = prefs(context).getInt(id.toString(), 0)

    /**
     * The count for the kick guard (G10 §3.9): null when it cannot be read, so a kick can never take "unknown" for
     * "all deferrals". An absent entry is 0 (no deferral was ever recorded).
     */
    fun countOrNull(context: Context, id: UUID): Int? = runCatching { prefs(context).getInt(id.toString(), 0) }.getOrNull()

    /** Clears [id]'s count and its cached SIM verdict (§3.8: the cache lives as long as its work id). */
    fun clear(context: Context, id: UUID) {
        prefs(context).edit().remove(id.toString()).remove(SIM_PREFIX + id).remove(CAUSE_PREFIX + id).commit()
    }

    /** The after-call SIM verdict cached for work [id] (§3.8), or null. */
    fun simVerdict(context: Context, id: UUID): String? = runCatching { prefs(context).getString(SIM_PREFIX + id, null) }.getOrNull()

    fun storeSimVerdict(context: Context, id: UUID, value: String) {
        prefs(context).edit().putString(SIM_PREFIX + id, value).commit()
    }

    /**
     * App-start prune (§3.7): drops the transcription entries (a bare id and its `sim:` entry) whose id is not in [liveIds],
     * the unfinished transcription work. Entries of any other shape (the summaries' `summary:<id>`, G10-D) are not this
     * reader's to judge and are kept. Returns how many entries were removed.
     */
    fun prune(context: Context, liveIds: Set<UUID>): Int {
        val p = prefs(context)
        val drop = p.all.keys.filter { key ->
            val id = runCatching { UUID.fromString(key.removePrefix(SIM_PREFIX).removePrefix(CAUSE_PREFIX)) }.getOrNull()
            id != null && (key == id.toString() || key == SIM_PREFIX + id || key == CAUSE_PREFIX + id) && id !in liveIds
        }
        if (drop.isEmpty()) return 0
        val edit = p.edit()
        drop.forEach(edit::remove)
        return if (edit.commit()) drop.size else 0
    }

    private const val SIM_PREFIX = "sim:"
    private const val CAUSE_PREFIX = "cause:"

    /** The attempts that were real failures. */
    fun realAttempts(runAttemptCount: Int, deferrals: Int): Int = (runAttemptCount - deferrals).coerceAtLeast(0)
}
