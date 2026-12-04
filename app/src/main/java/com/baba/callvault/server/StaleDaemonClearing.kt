/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.ListSep

/**
 * The launcher's "clear stale daemons before launching" step, with everything it touches behind [Env] so the decision
 * can be tested: a spared daemon must see no kill and no launch, an idle one must be killed.
 */
object StaleDaemonClearing {

    data class Staging(val path: String?, val growing: Boolean, val detail: SafeLine)

    interface Env {
        fun staging(): Staging

        /** Whether a call (any kind) is in progress by the audio mode; null when it could not be read. */
        fun inCall(): Boolean?

        /** What the daemon scan printed, or null when the shell failed. */
        fun probeOutput(): String?
        fun kill()
        fun log(line: SafeLine)
        fun warn(line: SafeLine)

        /** False once a spare has been withdrawn (see [SpareMemory]). */
        fun spareAllowed(inCall: Boolean?): Boolean
        fun noteSpared()

        /** Waits [ms] between the rechecks after a kill (a killed process takes a moment to leave the scan). Overridden in tests. */
        fun pause(ms: Long) { Thread.sleep(ms) }

        /** The staged session belongs to a call that is over (a later call began, or a call-free moment followed it). */
        fun orphanCallEnded(): Boolean
    }

    /** True when the caller may launch a recorder; false when a recording daemon was left alone and nothing may be launched. */
    fun clear(env: Env): Boolean {
        val staging = env.staging()
        val callUp = env.inCall()
        // A call is up, but the daemon's file is an EARLIER call's: sparing it would put this call into that file.
        val orphanEnded = staging.growing && callUp == true && env.orphanCallEnded()
        val inCall = if (orphanEnded) false else callUp
        if (orphanEnded) env.warn(SafeLine.of(RecorderLines.RS_SDC_ORPHAN_ENDED))
        if (staging.growing && callUp == null) env.log(SafeLine.of(RecorderLines.RS_SDC_CALL_UNREADABLE))
        val probe = if (staging.growing) StaleDaemonPolicy.parseProbe(env.probeOutput()) else StaleDaemonPolicy.Probe.Unknown
        val facts = SafeLine.of(
            RecorderLines.RS_SDC_FACTS,
            if (callUp == null) Arg.line(SafeLine.of(RecorderLines.RS_SDC_UNKNOWN)) else Arg.flag(callUp),
            Arg.flag(orphanEnded),
            staging.path?.let { Arg.recording(it.substringAfterLast('/')) } ?: Arg.line(SafeLine.of(RecorderLines.RS_SDC_NONE)),
            Arg.line(staging.detail),
            when (probe) {
                is StaleDaemonPolicy.Probe.Hosts -> Arg.line(SafeLine.of(RecorderLines.RS_SDC_HOSTS, Arg.list(probe.pids.map { Arg.pid(it) }, ListSep.COMMA)))
                StaleDaemonPolicy.Probe.Unknown -> Arg.line(SafeLine.of(RecorderLines.RS_SDC_UNKNOWN))
            },
        )
        val action = StaleDaemonPolicy.decide(staging.growing, probe, inCall)
        if (action == StaleDaemonPolicy.Action.SPARE && !env.spareAllowed(inCall)) {
            env.warn(SafeLine.of(RecorderLines.RS_SDC_NOT_SPARING, Arg.line(facts)))
            return killAndConfirm(env, probe)
        }
        return when (action) {
            StaleDaemonPolicy.Action.SPARE -> {
                env.noteSpared()
                env.log(SafeLine.of(RecorderLines.RS_SDC_SPARED, Arg.line(facts)))
                false
            }
            StaleDaemonPolicy.Action.KILL_THEN_LAUNCH -> {
                if (staging.growing && inCall == false) {
                    env.warn(SafeLine.of(RecorderLines.RS_SDC_KILL_ORPHAN, Arg.line(facts)))
                } else {
                    env.log(SafeLine.of(RecorderLines.RS_SDC_KILL_STALE, Arg.line(facts)))
                }
                killAndConfirm(env, probe)
            }
        }
    }

    /**
     * Kills, then checks the scanned hosts are gone before the caller may launch (a second host racing the first is the worse failure).
     * Only a scan that named pids can be checked; an unreadable recheck keeps today's answer (true) and says so.
     */
    private fun killAndConfirm(env: Env, probe: StaleDaemonPolicy.Probe): Boolean {
        env.kill()
        if (probe !is StaleDaemonPolicy.Probe.Hosts || probe.pids.isEmpty()) return true
        var survivors: Set<Int> = probe.pids.toSet()
        repeat(RECHECKS) { attempt ->
            val after = StaleDaemonPolicy.parseProbe(env.probeOutput())
            if (after !is StaleDaemonPolicy.Probe.Hosts) {
                env.log(SafeLine.of(RecorderLines.RS_SDC_RECHECK_UNREADABLE))
                return true
            }
            survivors = after.pids.toSet().intersect(probe.pids.toSet())
            if (survivors.isEmpty()) return true
            if (attempt < RECHECKS - 1) env.pause(RECHECK_GAP_MS)
        }
        env.warn(SafeLine.of(RecorderLines.RS_SDC_STILL_ALIVE, Arg.list(survivors.map { Arg.pid(it) }, ListSep.COMMA)))
        return false
    }

    private const val RECHECKS = 3
    private const val RECHECK_GAP_MS = 300L
}
