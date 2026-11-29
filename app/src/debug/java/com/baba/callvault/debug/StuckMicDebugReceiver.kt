/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.server.ArmFirst
import com.baba.callvault.server.DebugLeakDump
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.MicOpAutoHeal
import com.baba.callvault.system.diagnostics.CallEndLog

/**
 * DEBUG BUILDS ONLY (this file is in the debug source set; a release build has neither the class nor the manifest entry).
 * Lets the test harness prove the stuck-microphone heal (GitHub #92) without a real call:
 *
 *  - `adb shell am broadcast -a com.baba.callvault.debug.LEAK_CAPTURE -n <pkg>/com.baba.callvault.debug.StuckMicDebugReceiver`
 *    makes the recorder open and start a microphone capture it never releases. The shell RECORD_AUDIO op now runs.
 *  - `... -a com.baba.callvault.debug.LEAK_CAPTURE_STOPPED ...` (BabApps #414) the same, but the capture is then stopped: it stays
 *    registered with the recorder and never released, with NO microphone op running. `RUN_HEAL` must now release it in place:
 *    expect `... → RELEASE_STRAY` and `the microphone indicator is clear (RELEASE_IN_PLACE)`.
 *  - `... -a com.baba.callvault.debug.RUN_HEAL ...` runs the end-of-call check (after its 8 s settle): expect
 *    `mic heal:` lines in the always-on log saying the op was cleared by RELEASE_IN_PLACE.
 *  - `... -a com.baba.callvault.debug.FORCE_RESPAWN_ARM_FIRST ...` the same, but the successor is armed before the old recorder
 *    is killed (to measure whether a call's far side survives the overlap).
 *  - `... -a com.baba.callvault.debug.FORCE_RESPAWN ...` makes the recorder start its successor now, whatever the mic op
 *    says: the proof of the no-ADB respawn (switch Wireless debugging off / stop adbd first). Lines: `mic heal: respawn: ...`.
 *
 * The exported flag is needed for `am broadcast` from the shell; nothing here is reachable in a release build.
 */
class StuckMicDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                when (intent.action) {
                    ACTION_LEAK, ACTION_LEAK_STOPPED -> {
                        val key = if (intent.action == ACTION_LEAK_STOPPED) DebugLeakDump.KEY_STOPPED else DebugLeakDump.KEY
                        val answer = runCatching { RecorderConnection.service?.diagnosticDump(key, null) }
                            .getOrElse { "failed: ${it.message}" }
                        CallEndLog.record(app, "mic heal debug: leak capture (${if (key == DebugLeakDump.KEY_STOPPED) "op stopped, record kept" else "op running"}) → $answer")
                    }
                    ACTION_HEAL -> MicOpAutoHeal.scheduleAfterCall(app, com.baba.callvault.services.recording.CheckAfter.DEBUG_BROADCAST)
                    ACTION_RESPAWN, ACTION_RESPAWN_ARM_FIRST -> {
                        // The arm-first variant arms the successor BEFORE the old recorder is killed: for measuring, on a
                        // WhatsApp call, whether the far side survives an overlap. Production always kills first.
                        ArmFirst.requested = intent.action == ACTION_RESPAWN_ARM_FIRST
                        try {
                            val out = MicOpAutoHeal.respawnRecorder(app)
                            CallEndLog.record(app, "mic heal debug: forced respawn (armFirst=${ArmFirst.requested}) → ${out.kind} ${out.detail}")
                        } finally {
                            ArmFirst.requested = false
                        }
                    }
                    else -> CallEndLog.record(app, "mic heal debug: unknown action ${intent.action}")
                }
            } finally {
                result.finish()
            }
        }.apply { isDaemon = true; name = "cv-stuckmic-debug" }.start()
    }

    companion object {
        const val ACTION_LEAK = "com.baba.callvault.debug.LEAK_CAPTURE"
        const val ACTION_LEAK_STOPPED = "com.baba.callvault.debug.LEAK_CAPTURE_STOPPED"
        const val ACTION_HEAL = "com.baba.callvault.debug.RUN_HEAL"
        const val ACTION_RESPAWN = "com.baba.callvault.debug.FORCE_RESPAWN"
        const val ACTION_RESPAWN_ARM_FIRST = "com.baba.callvault.debug.FORCE_RESPAWN_ARM_FIRST"
    }
}
