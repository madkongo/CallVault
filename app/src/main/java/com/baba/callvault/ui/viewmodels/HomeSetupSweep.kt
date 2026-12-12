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
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.health.SetupFingerprint
import com.baba.callvault.data.health.SetupHealth
import com.baba.callvault.data.health.SetupHealthDeriver
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

private const val TAG = "CV:HomeViewModel"

/**
 * Reconciles the call log against the calls CallVault observed, then derives what the card says.
 * IO-bound (a content-provider query), so callers must be off the main thread. Best-effort
 * throughout: anything unreadable yields Unverified rather than an invented failure.
 *
 * The newest gap this pass found is persisted via [SetupHealthStore.recordGap] BEFORE deriving,
 * and derive() reads a fresh copy of the facts afterwards. Deriving straight from the gap this pass
 * happened to find (and never persisting it) was the bug: the watermark advance a few lines above
 * moves past that same entry, so the very next resume's sweep no longer finds it, and a warning
 * that was never written down has nothing to survive on.
 *
 * [isReady] is [HomeStatus.isReady] from the status this same [refresh] call just computed. It is
 * threaded into [SetupHealthStore.observationWindowStart] on EVERY sweep (not only while ready):
 * a not-ready reading restarts the window forward so a call CallVault genuinely could not have
 * recorded is never later judged as a failure once the setup is fixed and status returns to READY.
 * While ready, an already-established window start is left alone — that is what keeps a daemon
 * that dies mid-call, despite the status card reading READY, still caught as a gap.
 */
internal fun sweepHomeSetupHealth(appContext: Context, preferences: AppPreferences, isReady: Boolean): SetupHealth = runCatching {
    val store = SetupHealthStore(appContext)
    val facts = store.read()
    val windowStart = store.observationWindowStart(isReady, System.currentTimeMillis())
    // N2-088 (G12-A2): each unobserved call is judged by the settings in force at ITS time (the master switch, phone calls and the
    // two auto-record switches, kept in a history), not by the settings of the moment Home opens. A read that failed keeps a call
    // pending and the watermark below it; see SetupGapSweep.
    val liveState = com.baba.callvault.data.health.ExpectState.fromPreferences(preferences)
    val result = com.baba.callvault.data.health.SetupGapSweep.forApp(appContext) { liveState }.run(
        entries = CallLogReader.entriesSince(appContext, facts.sweepWatermark),
        facts = facts,
        windowStart = windowStart,
    )
    if (result.newWatermark != facts.sweepWatermark) store.setSweepWatermark(result.newWatermark)
    result.gaps.maxByOrNull { it.startedAt }?.let { store.recordGap(it.startedAt, it.label) }
    SetupHealthDeriver.derive(store.read(), SetupFingerprint.of(preferences))
}.getOrElse { e ->
    AppLogger.w(TAG, SafeLine.of(UiLines.HOME_SETUP_SWEEP_FAILED, Arg.failure(e)).render())
    SetupHealth.Unverified
}

