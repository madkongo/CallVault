/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import android.content.Context
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.SupersededOriginals
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.services.recording.aftercall.AfterCallWork
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SyncScheduler
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * The lift (G09-A F2, design 3.5): after the card judged the window (`reviewed` and `catchup` set), everything the freeze held
 * back is handed on, and only then are the window keys cleared in ONE commit. The hand-offs are idempotent (the copier verifies an
 * existing Drive copy; a transcript that exists is not run again), so a process death halfway just runs the lift again at the next
 * start. The sweep catches calls from before `since` as well.
 */
object FreezeLift {

    /** @return how many calls were handed on, or null when nothing was owed or the catalog could not be read (finished at next start). */
    suspend fun finishIfOwed(context: Context): Int? {
        val prefs = AppPreferences(context)
        val raw = prefs.rawValues()
        if (!DistributionFreeze.catchupOwed(raw)) return null
        // A filter that became unreadable again in the meantime keeps the freeze: nothing is lifted.
        if (DistributionFreeze.unknownUnits(raw).isNotEmpty()) return null
        val since = raw[DistributionFreeze.SINCE] as? Long ?: 0L
        // A superseded original (a repaired call's cut-off file) is never handed on: its data is parked, not distributed.
        val entries = RecordingCatalog.allOrNull(context)?.let { SupersededOriginals.withoutOrNull(context, it) { e -> e.displayName } }
        if (entries == null) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.FREEZE_LIFT_CATALOG_UNREAD))
            return null
        }
        return try {
            lift(context, prefs, entries, since)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            CallEndLog.record(context, SafeLine.of(LibraryLines.FREEZE_LIFT_FAILED, Arg.cls(e)))
            null
        }
    }

    /** Seam for tests: what the lift does with the entries once the catalog was read. */
    internal suspend fun lift(
        context: Context,
        prefs: AppPreferences,
        entries: List<RecordingEntry>,
        since: Long,
        handOff: (Context, String, Uri, String) -> Unit = AfterCallDecision::runHeldHandOffs,
        afterHandOffs: suspend (Context) -> Unit = ::rescheduleAfterHandOffs,
        routeHeld: (Context, String, Uri, String) -> Unit = { c, n, u, m -> AfterCallDecision.routeAtCallEnd(c, u, n, m, isHeld = true) },
    ): Int? {
        // Unreadable store: UNKNOWN. Nothing is handed on against a guess (BabApps #548, M1).
        val held = AfterCallDecisions.pendingNamesOrNull(context) ?: return null
        val backupOn = prefs.isAfterCallBackupWhileWaiting()
        var handedOn = 0
        var failed = 0
        for (entry in entries) {
            val local = entry.localUri ?: continue
            if (entry.lastModified < since) continue
            val mime = if (entry.displayName.endsWith(".m4a", ignoreCase = true)) "audio/mp4" else "audio/ogg"
            if (entry.displayName in held) {
                // A waiting call gets the Drive route only (its transcription waits for the answer), and only with backup on and no Delete tapped.
                val deleting = AfterCallDecisions.peek(context, entry.displayName)?.deleteRequested != false
                if (backupOn && !deleting) runCatchingSuspend { routeHeld(context, entry.displayName, Uri.parse(local), mime) }
                continue
            }
            // One call that throws never costs the others their hand-off; it is named by class only and left for the next start.
            try {
                handOff(context, entry.displayName, Uri.parse(local), mime)
                handedOn++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                failed++
                CallEndLog.record(context, SafeLine.of(LibraryLines.FREEZE_LIFT_ENTRY_FAILED, Arg.cls(e)))
            }
        }
        if (failed > 0) {
            // Not done: the window stays, so the next start runs the (idempotent) lift again for the calls that did not go.
            CallEndLog.record(context, SafeLine.of(LibraryLines.FREEZE_LIFT_INCOMPLETE, Arg.count(failed), Arg.count(handedOn)))
            return null
        }
        afterHandOffs(context)
        prefs.writeFreezeWindow(DistributionFreeze.clearedWindow())
        CallEndLog.record(context, SafeLine.of(LibraryLines.FREEZE_LIFT_DONE, Arg.count(handedOn)))
        return handedOn
    }

    private suspend fun rescheduleAfterHandOffs(context: Context) {
        runCatchingSuspend { SyncScheduler.apply(context) }
        val now = System.currentTimeMillis()
        AfterCallDecisions.all(context).forEach {
            AfterCallWork.scheduleUnansweredCheck(context, it.displayName, AfterCallPolicy.remainingUnansweredDelayMs(it.askedAt, now), replace = true)
        }
    }
}
