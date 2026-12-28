/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.utils.PromotedWork
import androidx.work.WorkManager
import com.baba.callvault.data.UserWrites
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock

/**
 * The two transcription Stops (G10 §3.1, #271, H6). Neither ever touches another call's after-call run that is waiting.
 *
 * | Stop | Acts on | Never touches |
 * |---|---|---|
 * | pill / sheet: [stopWhatRuns] | the decoding runs (gate-tracked, any stage), the queued taps, the sweep and its retry | after-call runs queued or in their prelude; parked after-call runs |
 * | a recording's Stop: [stopRecording] | that recording's runs, its tap chain, its own after-call run and parked runs, through renames | every other recording; the 2.5.1 shared chain |
 *
 * Both write UserStop on the tokens BEFORE cancelling work, so the worker's own system stop cannot win (H5), and both end
 * with the per-name stale-row release, from this still-alive process.
 */
object TranscriptionStops {

    private const val TAG = "CV:TranscriptionStops"

    /**
     * The one launch every Stop button uses (§3.6, N2-105): on the process scope, so a sheet that closes or a screen that
     * rotates the moment Stop is tapped cannot cut the clean-up short. [displayName] null is the pill's Stop.
     */
    fun fromScreen(context: Context, displayName: String? = null): Job {
        val app = context.applicationContext
        return UserWrites.launchDurable(UserWrites.Kind.STOP) {
            if (displayName == null) TranscriptionScheduler.stopNow(app) else TranscriptionScheduler.stopNow(app, displayName)
        }
    }

    /** The pill's "stop what runs". Returns how many stale rows were released. */
    suspend fun stopWhatRuns(context: Context): Int {
        val workManager = WorkManager.getInstance(context)
        // 1. The decoding runs: their tokens first (in memory, so this holds even when WorkManager does not answer), then
        // exactly their work ids. A worker still in its prelude (an after-call SIM wait, a gate refusal) holds no gate slot.
        val decoding = TranscriptionRunGate.decodingWorkIds()
        EngineRuns.interruptDecoding(Interrupt.UserStop)
        decoding.forEach { id ->
            PromotedWork.cancelWorkById(workManager, id)
            TranscriptionDeferrals.clear(context, id)
        }
        // 2. The queued taps, by their kind tag; never an after-call run. Under the kick's order lock, and with a cancel by
        // tag after the per-id ones, so a tap a kick rebuilds meanwhile is cancelled too: the Stop wins (r2 L2).
        TranscriptionKick.stopOrder.withLock {
            val taps = TranscriptionWorkList.byTag(context, TranscriptionTags.Kind.TAP.tag)
            if (taps == null) CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_STOP_WORK_LIST_UNREAD))
            taps?.filterNot { it.state.isFinished }?.forEach {
                PromotedWork.cancelWorkById(workManager, it.id)
                TranscriptionDeferrals.clear(context, it.id)
            }
            PromotedWork.cancelAllWorkByTag(workManager, TranscriptionTags.Kind.TAP.tag)
        }
        // 3. The 2.5.1 tap chain and the queue drain (both on the old shared name, §3.10), and the sweep with its retry.
        PromotedWork.cancelUniqueWork(workManager, TranscriptionScheduler.MANUAL_WORK_NAME)
        PromotedWork.cancelUniqueWork(workManager, TranscriptionScheduler.WORK_NAME)
        PromotedWork.cancelUniqueWork(workManager, TranscriptionScheduler.SWEEP_RETRY_WORK_NAME)
        // The sweep's Saver-held retry too (G10-C): it is the same drain, waiting for a charger.
        PromotedWork.cancelUniqueWork(workManager, TranscriptionHolds.SWEEP_RETRY_CHARGER_WORK_NAME)
        // 4. Parked taps and a parked queue drain are queued taps too; a parked after-call run is another call's and stays.
        TranscriptionParking.all(context).filterNot { it.afterCall }.forEach {
            TranscriptionParking.clear(context, it.key)
            PromotedWork.cancelUniqueWork(workManager, TranscriptionScheduler.PARKED_WORK_PREFIX + it.key)
            // A Stop is the user's: a stopped held run's finished passes go too, as a running run's do (G10-C r1 L7).
            it.displayName?.let { name -> PassCheckpoint.deleteFor(context, listOf(name)) }
        }
        // A parked queue drain that already started has lost its record and carries kind:sweep, so neither the loop above
        // nor the tap tag reaches it: cancelled by its unique name, unconditionally (R2-L1). Parked taps carry kind:tap.
        PromotedWork.cancelUniqueWork(workManager, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.Parked(null, null, false, null, false).key)
        // Cancelling the periodic work removes its schedule too; the schedule is put back as the mode says.
        TranscriptionScheduler.apply(context)
        val released = TranscriptionQueue.releaseStaleWork(context)
        AppLogger.i(TAG, "Transcription stopped from the pill (${decoding.size} decoding); $released row(s) released")
        return released
    }

    /**
     * A recording's Stop: [displayName] and every name forwarding to it (a rename since it was queued, §3.2). Needs no
     * WorkManager query: the token interrupt and the cancel by unique name both act without one. The 2.5.1 shared chain
     * cannot be split per recording, so it is never cancelled here (§3.10); its run of this recording still meets the token.
     */
    suspend fun stopRecording(context: Context, displayName: String): Int {
        val workManager = WorkManager.getInstance(context)
        val names = TranscriptionControl.resolvedNames(context, listOf(displayName))
        val reached = EngineRuns.interruptFor(names, RunKind.TRANSCRIPTION, Interrupt.UserStop)
        // Stop means stop for this recording (r2 M1): its tap chain AND its own after-call run and parked runs, so nothing
        // queued transcribes it later against the Stop. Under the kick's order lock, so a kick cannot rebuild one after (r2 L2).
        TranscriptionKick.stopOrder.withLock {
            names.forEach { name ->
                listOf(TranscriptionControl.TAP_WORK_PREFIX, TranscriptionScheduler.AFTER_CALL_WORK_PREFIX).forEach { prefix ->
                    // Only to clear the deferral counts of what is cancelled; an unread list leaves them to the app-start prune.
                    TranscriptionWorkList.byUniqueName(context, prefix + name)?.forEach { TranscriptionDeferrals.clear(context, it.id) }
                    PromotedWork.cancelUniqueWork(workManager, prefix + name)
                }
                TranscriptionParking.all(context).filter { it.displayName == name }.forEach { TranscriptionParking.clear(context, it.key) }
                // By its unique name, unconditionally, as Delete does: a parked request that started has lost its record
                // and may be waiting again (R2-M1). Both kinds' keys (G10-C K3), whatever the record held.
                TranscriptionParking.keysFor(name).forEach { PromotedWork.cancelUniqueWork(workManager, TranscriptionScheduler.PARKED_WORK_PREFIX + it) }
            }
        }
        val released = TranscriptionQueue.releaseStaleWork(context)
        AppLogger.i(TAG, "A recording's transcription stopped ($reached run(s) reached); $released row(s) released")
        return released
    }
}
