/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger

/**
 * The recorder's answer to `captureDiagnostics()`: what the last capture noticed about its own health, or why the
 * last app-call capture never started ([VoipStartFailure]).
 *
 * Review N21: the reason must reach the app for its own call and only that call. A stop that finds no session — the
 * app's stop arriving while the slow VoIP start is still being built, then failing — leaves the reason in place, and
 * an accepted app-call start clears what the previous call left.
 *
 * Review N21b: either answer carries, after [CaptureRecoveryLog.MARKER], the summary of how the capture's records had
 * to be built or started when the normal way failed — nothing at all when every one was built normally.
 */
internal class CaptureDiagnosticsSlot(
    private val recovery: CaptureRecoveryLog = CaptureRecoveryLog.current,
) {

    /**
     * A stopped session whose file may still be in progress (BabApps #432): its diagnostics are read live, so the finish line
     * and the levels the encoder publishes as it ends reach the app's late poll. Dropped (frozen into [stored]) once its finish
     * line is no longer UNFINALISED, so the session and its buffers are not held until the next call.
     */
    private class Live(val session: RecordingSession, val routeLine: String, val recovery: String)

    @Volatile private var live: Live? = null
    @Volatile private var stored: String = ""

    val value: String
        get() {
            val l = live ?: return stored
            val health = runCatching { l.session.captureDiagnostics() }.getOrElse {
                AppLogger.w(TAG, "Could not read the capture's health: ${it.message}")
                ""
            }
            val text = CaptureRecoveryLog.append(listOf(l.routeLine, health).filter { it.isNotEmpty() }.joinToString("\n"), l.recovery)
            val finish = com.baba.callvault.server.encoder.FinishLine.parse(health)
            if (finish == null || finish.state != com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED) {
                synchronized(this) { if (live === l) { stored = text; live = null } }
            }
            return text
        }

    /**
     * A stop has begun on [session] (BabApps #432): from now on the answer is that session's own, read live, so an answer
     * given before the stop has finished is never the previous call's. The route and the recovery summary come at [sessionEnded].
     */
    fun stopBegan(session: RecordingSession?) {
        if (session == null) return
        live = Live(session, "", "")
    }

    /** A new app-call start was accepted: nothing from an earlier call may be read as this one's. */
    fun startAccepted() {
        live = null
        stored = ""
        recovery.reset()
    }

    fun startFailed(error: Throwable) {
        live = null
        stored = CaptureRecoveryLog.append(VoipStartFailure.line(error), recovery.drain())
    }

    /** A stop tore [session] down. With no session there is nothing new to say, so a start failure stays readable. */
    fun sessionEnded(session: RecordingSession?, routeLine: String = "") {
        if (session == null) return
        // The route leads (review C131); the capture's own health follows it unchanged, read live until its file is finished.
        live = Live(session, routeLine, recovery.drain())
    }

    private companion object {
        const val TAG = "CV:RecorderServer"
    }
}
