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

    /**
     * The previous capture, when a new start was accepted while it was still finishing its file (round 2, L3): its finish line
     * is still answered (read live, then frozen), so the app's late poll for THAT capture finds its own line and never reads
     * the new capture's as its end.
     */
    @Volatile private var previous: RecordingSession? = null
    @Volatile private var previousLine: String = ""

    val value: String
        get() {
            val cur = current()
            val prev = com.baba.callvault.server.encoder.FinishLine.previous(previousFinishLine())
            if (prev.isEmpty()) return cur
            // Before the recovery marker (round 4): the app reads finish lines only from the health part, never from the summary.
            val (health, recovery) = CaptureRecoveryLog.split(cur)
            return CaptureRecoveryLog.append(listOfNotNull(health?.takeIf { it.isNotEmpty() }, prev).joinToString("\n"), recovery.orEmpty())
        }

    private fun previousFinishLine(): String {
        val p = previous ?: return previousLine
        val line = runCatching { p.finishLine() }.getOrDefault("")
        if (com.baba.callvault.server.encoder.FinishLine.parse(line)?.state != com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED) {
            synchronized(this) { if (previous === p) { previousLine = line; previous = null } }
        }
        return line
    }

    private fun current(): String {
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
    @Synchronized
    fun stopBegan(session: RecordingSession?) {
        if (session == null || keptAsPrevious(session)) return
        live = Live(session, "", "")
    }

    /** The id of the last start accepted ([startAccepted]); a stop or end of an older capture never becomes the answer again. */
    @Volatile private var acceptedId = 0L

    /**
     * BabApps #693: a stop or teardown of a capture older than the last accepted start (the app call's posted teardown, run after a
     * carrier start was accepted) keeps only its finish line, as a previous capture, and never hides the newer capture's lines.
     */
    private fun keptAsPrevious(session: RecordingSession): Boolean {
        val line = runCatching { session.finishLine() }.getOrDefault("")
        val r = com.baba.callvault.server.encoder.FinishLine.parse(line) ?: return false
        if (r.id >= acceptedId) return false
        if (r.state == com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED) { previous = session; previousLine = "" }
        else { if (previous === session) previous = null; previousLine = line }
        return true
    }

    /** A new app-call start was accepted: nothing from an earlier call may be read as this one's. */
    /**
     * A start was accepted as capture [id] (round 2, B1-2): nothing an earlier call left is answered as this one's. The answer is
     * this capture's "started" line until its stop, which the app reads right after its start to learn its own id. A previous
     * capture still finishing its file keeps only its finish line (see [previous]).
     */
    @Synchronized
    fun startAccepted(id: Long) {
        acceptedId = id
        val l = live
        val stillFinishing = l != null && com.baba.callvault.server.encoder.FinishLine.parse(runCatching { l.session.finishLine() }.getOrDefault(""))
            ?.state == com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED
        previous = if (stillFinishing) l?.session else null
        // BabApps #693: a previous capture that already finished keeps its final line too, so the app's stop of THAT capture,
        // read after this start, still finds its own finish. Never an UNFINALISED line of a capture no longer read live.
        previousLine = if (stillFinishing) "" else finishedLine(l)
        live = null
        stored = com.baba.callvault.server.encoder.FinishLine.line(id, com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED, null, null)
        recovery.reset()
    }

    /** The final finish line of the capture last answered (live, or frozen in [stored]), or "" when it has none. */
    private fun finishedLine(l: Live?): String {
        val text = if (l != null) runCatching { l.session.finishLine() }.getOrDefault("") else CaptureRecoveryLog.split(stored).first
        val r = com.baba.callvault.server.encoder.FinishLine.parse(text) ?: return ""
        if (r.state == com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED) return ""
        return com.baba.callvault.server.encoder.FinishLine.line(r.id, r.state, r.muxOk, r.eosOk)
    }

    /**
     * The start of capture [id] failed on every path (round 3, B2-2): its final line is FAILED with nothing written (mux=none),
     * so the app does not wait for it and takes the empty-capture path. Only when the answer is still that capture's start line.
     */
    @Synchronized
    fun captureFailed(id: Long, routeLine: String = "") {
        if (live != null) return
        if (com.baba.callvault.server.encoder.FinishLine.parse(stored)?.id != id) return
        val failed = com.baba.callvault.server.encoder.FinishLine.line(id, com.baba.callvault.server.encoder.FinishLine.State.FAILED, null, null)
        // A route line (the root scrcpy refusal) leads, as it does for a capture that ran; the app reads `path=` lines apart from the finish line.
        stored = if (routeLine.isEmpty()) failed else routeLine + "\n" + failed
    }

    @Synchronized
    fun startAccepted() {
        live = null
        stored = ""
        recovery.reset()
    }

    @Synchronized
    fun startFailed(error: Throwable) {
        live = null
        stored = CaptureRecoveryLog.append(VoipStartFailure.line(error), recovery.drain())
    }

    /** A stop tore [session] down. With no session there is nothing new to say, so a start failure stays readable. */
    @Synchronized
    fun sessionEnded(session: RecordingSession?, routeLine: String = "") {
        if (session == null || keptAsPrevious(session)) return
        // The route leads (review C131); the capture's own health follows it unchanged, read live until its file is finished.
        live = Live(session, routeLine, recovery.drain())
    }

    private companion object {
        const val TAG = "CV:RecorderServer"
    }
}
