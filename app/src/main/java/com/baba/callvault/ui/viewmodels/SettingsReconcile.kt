/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.services.recording.VoipToggleEffects
import com.baba.callvault.system.interop.TranscriptSidecarBackfillWorker
import com.baba.callvault.system.storage.HideRecordings
import com.baba.callvault.system.storage.RetentionScheduler
import com.baba.callvault.system.storage.SyncScheduler
import com.baba.callvault.system.updates.UpdateScheduler
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * What an imported settings file has to do after the preferences are written (review C96).
 *
 * Importing only wrote preferences, so a file that turned "Record app calls" on left detection unregistered and the
 * policy unarmed until the next process start (app calls lost while Settings showed the switch on), and a changed
 * transcription, sync, retention or update schedule was not applied. This replays what the individual toggles do:
 * the same effect functions, nothing new.
 *
 * Order: the mode check first (a switch this phone or mode cannot honour is turned off, as at app start), then the
 * app-call effect on the caller's thread (the toggle's own effects start the foreground service, which wants the
 * foreground tap), then the four schedulers off the main thread in a process-wide scope, so closing Settings cannot
 * cancel half of them. Each step logs its failure and never stops the next.
 */
object SettingsReconcile {

    private const val TAG = "CV:SettingsReconcile"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * What an import can change that has an effect of its own (#243), read BEFORE the write on the thread that writes, so no
     * other write can land between the read and the apply.
     */
    class ImportBefore(val voip: Boolean, val hideRecordings: Boolean, val transcriptSidecar: Boolean, val updateCheck: Boolean) {
        companion object {
            fun read(prefs: AppPreferences) = ImportBefore(
                voip = prefs.isVoipRecordingEnabled(),
                hideRecordings = prefs.isHideRecordingsEnabled(),
                transcriptSidecar = prefs.isWriteTranscriptSidecarEnabled(),
                updateCheck = prefs.isUpdateCheckEnabled(),
            )
        }
    }

    class Effects(
        val reconcileModes: () -> Unit,
        val isVoipOn: () -> Boolean,
        val applyVoip: (Boolean) -> Unit,
        val applyTranscription: () -> Unit,
        val applySync: () -> Unit,
        val applyRetention: () -> Unit,
        val applyUpdates: () -> Unit,
        /** D3-1: an import may change carrier recording or the Wi-Fi-both-sides choice; the loopback policy is brought into line again (a no-op while the recorder is down). */
        val resyncLoopbackArm: () -> Unit = {},
        val isHideRecordingsOn: () -> Boolean = { false },
        val applyHideRecordings: () -> Unit = {},
        val isTranscriptSidecarOn: () -> Boolean = { false },
        val backfillTranscriptSidecar: () -> Unit = {},
        val isUpdateCheckOn: () -> Boolean = { true },
        val clearUpdateTag: () -> Unit = {},
    )

    /** The real effects, the very ones the Settings toggles run. */
    fun effectsFor(context: Context): Effects {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        return Effects(
            reconcileModes = { prefs.disableWhatModeCannotDo(prefs.getPrivilegedMode()) },
            isVoipOn = { prefs.isVoipRecordingEnabled() },
            applyVoip = { on -> VoipToggleEffects.apply(app, on) },
            applyTranscription = { TranscriptionScheduler.apply(app) },
            applySync = { SyncScheduler.apply(app) },
            applyRetention = { RetentionScheduler.apply(app) },
            applyUpdates = { UpdateScheduler.apply(app) },
            resyncLoopbackArm = { VoipToggleEffects.resync(app) },
            isHideRecordingsOn = { prefs.isHideRecordingsEnabled() },
            applyHideRecordings = { HideRecordings.applyAsync(app) },
            isTranscriptSidecarOn = { prefs.isWriteTranscriptSidecarEnabled() },
            backfillTranscriptSidecar = { TranscriptSidecarBackfillWorker.enqueue(app) },
            isUpdateCheckOn = { prefs.isUpdateCheckEnabled() },
            clearUpdateTag = { prefs.clearAvailableUpdate() },
        )
    }

    /** For callers that only know whether app calls were on: every other effect is judged as unchanged. */
    fun afterImport(
        voipBefore: Boolean,
        effects: Effects,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Job = afterImport(
        ImportBefore(voipBefore, effects.isHideRecordingsOn(), effects.isTranscriptSidecarOn(), effects.isUpdateCheckOn()),
        effects,
        dispatcher,
    )

    /**
     * Replays what each changed switch does by itself (the same effect functions the toggles call, nothing new):
     * the mode check, app calls, then off the main thread the hide-recordings re-apply, the transcript sidecar backfill, the
     * update-tag clear and the four schedulers.
     *
     * @return the job of the background part, for tests to wait on.
     */
    fun afterImport(
        before: ImportBefore,
        effects: Effects,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Job {
        step("mode check", effects.reconcileModes)
        val voipNow = runCatching(effects.isVoipOn).getOrDefault(before.voip)
        if (voipNow != before.voip) {
            AppLogger.i(TAG, "Import changed app calls to ${if (voipNow) "on" else "off"}; applying it now")
            step("app calls", { effects.applyVoip(voipNow) })
        }
        val hideNow = runCatching(effects.isHideRecordingsOn).getOrDefault(before.hideRecordings)
        val sidecarNow = runCatching(effects.isTranscriptSidecarOn).getOrDefault(before.transcriptSidecar)
        val updateNow = runCatching(effects.isUpdateCheckOn).getOrDefault(before.updateCheck)
        return scope.launch(dispatcher) {
            if (hideNow != before.hideRecordings) step("hide recordings", effects.applyHideRecordings)
            if (sidecarNow && !before.transcriptSidecar) step("transcript sidecar backfill", effects.backfillTranscriptSidecar)
            if (!updateNow && before.updateCheck) step("update tag", effects.clearUpdateTag)
            step("transcription schedule", effects.applyTranscription)
            step("sync schedule", effects.applySync)
            step("retention schedule", effects.applyRetention)
            step("update check", effects.applyUpdates)
            step("loopback arm", effects.resyncLoopbackArm)
        }
    }

    private fun step(what: String, block: () -> Unit) {
        runCatching(block).onFailure { AppLogger.e(TAG, "Applying the import's $what failed: ${it.message}", it) }
    }
}
