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

    /**
     * The call watch's spares (review H3): [live] = a spare's audio is being written (the recorder captures a dead-app call); [hostPids] =
     * the recorders that wrote a spare with audio that waits for adoption. Neither is in the app's own session record.
     */
    data class WatchSpares(val live: Boolean, val hostPids: Set<Int>) { companion object { val NONE = WatchSpares(false, emptySet()) } }

    interface Env {
        fun staging(): Staging

        /** The call watch's spares on disk; none by default. */
        fun watchSpares(): WatchSpares = WatchSpares.NONE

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

        /** SIGKILLs these pids (the first kill did not take). A no-op by default; the launcher runs `kill -9`. */
        fun killHard(pids: List<Int>) {}

        /** Waits [ms] between the rechecks after a kill (a killed process takes a moment to leave the scan). Overridden in tests. */
        fun pause(ms: Long) { Thread.sleep(ms) }

        /** The staged session belongs to a call that is over (a later call began, or a call-free moment followed it). */
        fun orphanCallEnded(): Boolean
    }

    /** True when the caller may launch a recorder; false when a recording daemon was left alone and nothing may be launched. */
    fun clear(env: Env): Boolean {
        watchHold(env)?.let { return it }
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
     * Review H3: a recorder that holds a call-watch recording is never killed by a cold-started app that cannot reach its binder yet.
     * A live watch capture (its spare is being written) is spared whatever the audio mode says and past the usual patience: the watch ends
     * it on its own caps (35 s quiet, 120 s unreadable, 4 h). A recorder whose pid wrote an ENDED spare waiting for adoption is spared under
     * the usual patience; after it the kill loses nothing, the spare is rescued from disk. Null = no watch recording held: today's clear.
     */
    private fun watchHold(env: Env): Boolean? {
        val watch = runCatching { env.watchSpares() }.getOrDefault(WatchSpares.NONE)
        if (!watch.live && watch.hostPids.isEmpty()) return null
        val probe = StaleDaemonPolicy.parseProbe(env.probeOutput())
        val hosts = (probe as? StaleDaemonPolicy.Probe.Hosts)?.pids
        if (hosts != null && hosts.isEmpty()) return null // no recorder host at all: nothing to spare
        val holder = when {
            watch.live -> true
            hosts != null -> hosts.any { it in watch.hostPids }
            else -> false // an unreadable scan cannot name the holder of an ENDED spare; that spare is rescued from disk
        }
        if (!holder) return null
        val line = SafeLine.of(
            RecorderLines.RS_SDC_WATCH_HELD, Arg.flag(watch.live),
            hosts?.let { h -> Arg.list(h.map { Arg.pid(it) }, ListSep.COMMA) } ?: Arg.line(SafeLine.of(RecorderLines.RS_SDC_UNKNOWN)),
        )
        if (!watch.live && !env.spareAllowed(env.inCall())) {
            env.warn(SafeLine.of(RecorderLines.RS_SDC_NOT_SPARING, Arg.line(line)))
            return killAndConfirm(env, probe)
        }
        env.noteSpared()
        env.log(line)
        return false
    }

    /**
     * Kills, then checks the scanned hosts are gone. A survivor is killed hard and checked once more; one that STILL survives is never
     * reported as "spared" (a lost call with a false "another daemon is recording" line): it is said loudly and the launch goes on, as
     * before the recheck existed. Only a scan that named pids can be checked; an unreadable recheck keeps true and says so.
     */
    private fun killAndConfirm(env: Env, probe: StaleDaemonPolicy.Probe): Boolean {
        env.kill()
        if (probe !is StaleDaemonPolicy.Probe.Hosts || probe.pids.isEmpty()) return true
        val scanned = probe.pids.toSet()
        var survivors = scanned
        repeat(RECHECKS) { attempt ->
            survivors = survivorsOf(env, scanned) ?: return true
            if (survivors.isEmpty()) return true
            if (attempt < RECHECKS - 1) env.pause(RECHECK_GAP_MS)
        }
        env.killHard(survivors.toList())
        env.pause(RECHECK_GAP_MS)
        survivors = survivorsOf(env, scanned) ?: return true
        if (survivors.isNotEmpty()) env.warn(SafeLine.of(RecorderLines.RS_SDC_KILL_FAILED, Arg.count(survivors.size)))
        return true
    }

    /** The scanned pids still in a fresh scan; null when the scan cannot be read (said once). */
    private fun survivorsOf(env: Env, scanned: Set<Int>): Set<Int>? {
        val after = StaleDaemonPolicy.parseProbe(env.probeOutput())
        if (after !is StaleDaemonPolicy.Probe.Hosts) {
            env.log(SafeLine.of(RecorderLines.RS_SDC_RECHECK_UNREADABLE))
            return null
        }
        return after.pids.toSet().intersect(scanned)
    }

    private const val RECHECKS = 3
    private const val RECHECK_GAP_MS = 300L
}
