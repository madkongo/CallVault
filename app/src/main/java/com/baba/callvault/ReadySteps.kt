/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import android.content.Context
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import java.util.concurrent.ConcurrentHashMap

/**
 * One step of the per-binder work (BabApps #562 round 2). The work runs once per delivery, so the steps are independent: a step that throws is told
 * and the next one runs. Without that, an early step's failure kept the VoIP policy from ever being armed for that recorder.
 */
internal object ReadySteps {
    enum class Step { VOIP_REARM, FRESH_BINDER, CALL_WATCH, TRUST_JOIN, OUTAGE, HOST_PID, DIAGNOSTICS, API_LEVEL, WIFI_WATCH, RING_LISTENER, START_RECOVERY, BATTERY_LIST, HANDOVER }

    /** The steps already told this process: a step that fails at every delivery is one line per kind, not one per delivery. */
    private val told = ConcurrentHashMap.newKeySet<Step>()

    /** Runs [block]; whatever it throws (a cancelled bounded call and an Error included) is told once per [step] and does not reach the next step. */
    fun run(context: Context, step: Step, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            AppLogger.w("CV:ReadyStep", "step $step failed: ${t.javaClass.simpleName}")
            if (told.add(step)) runCatching { com.baba.callvault.system.diagnostics.CallEndLog.record(context, SafeLine.of(CallEndLines.RC_READY_STEP_FAILED, Arg.code(step), Arg.failure(t))) }
        }
    }

    internal fun forgetForTest() = told.clear()
}
