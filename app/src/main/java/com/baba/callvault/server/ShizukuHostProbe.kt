/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines

/** How a round trip to the recorder host ended (W3-G05 §14.6). */
internal sealed class ProbeTrip {
    /** The host answered `isRecording()`. */
    data class Answered(val recording: Boolean) : ProbeTrip()

    /** No answer in time, the slot was busy, or the host threw something that is not a dead-binder error: UNKNOWN, nothing changes. */
    object Unknown : ProbeTrip()

    /** A `DeadObjectException` / `RemoteException`: a definitive failure. */
    data class Failed(val error: Throwable) : ProbeTrip()
}

/** What the retire step did, told by [RecorderBackend.retireProbedHost]. Only [RETIRED] means the host was destroyed. */
internal enum class ProbeRetire { RETIRED, REPLACED, CALL_UP, RECORDING_AT_LOCK, ANSWERED_AT_LOCK, MODE_CHANGED, LOCK_BUSY, REFUSED }

/** What one probe did, for the tests; the lines say the same in the log. */
internal enum class ProbeOutcome {
    ANSWERED, UNKNOWN, HOST_GONE, DURING_CALL, LAST_RECORDING, NO_BOOT_COUNT, STOOD_DOWN, BACKING_OFF, RETIRED, NOT_RETIRED
}

/** The retire count of one boot, saved so a kill of our process cannot allow more than the cap (design §16.1, MED-1). */
internal interface RetireLedger {
    /** Retires made in boot [boot]; 0 for another boot. */
    fun count(boot: Int): Int

    /** Saves one more retire for [boot] and returns true only when it reached storage (`commit()`). */
    fun record(boot: Int): Boolean
}

/** What the probe reads and does; the keep-alive builds the real one, tests a fake. */
internal interface ProbeEnv {
    fun nowMs(): Long
    fun bootCount(): Int
    fun ledger(): RetireLedger
    fun callActive(): Boolean
    fun pings(host: IRecorderService): Boolean
    fun roundTrip(host: IRecorderService): ProbeTrip
    fun retire(host: IRecorderService, beforeDestroy: () -> Boolean): ProbeRetire
    fun rewarm()
}

/**
 * The health probe of the Shizuku recorder host (BabApps N2-103, W3-G05 §14.6, §15.3, §16.1). Process-wide: the back-off and the
 * "last answered" pair outlive one keep-alive service instance.
 */
internal class ShizukuHostProbe {

    /** What the last answered round trip said, for one binder: a pair for another binder counts as "never answered" (§14.6). */
    private data class Answer(val binder: IBinder, val recording: Boolean)

    /** The retire this probe made: the binder it destroyed, and when (§16.1: its death is not a failure to relaunch from). */
    private data class OwnRetire(val binder: IBinder, val atMs: Long)

    /** What was last said this down period, so one line is written per period and not one per tick. */
    private enum class Said { UNKNOWN, DURING_CALL, LAST_RECORDING, BACKING_OFF, STOOD_DOWN, NO_BOOT_COUNT, WORKER_FAILED }

    @Volatile private var lastAnswer: Answer? = null
    @Volatile private var ownRetire: OwnRetire? = null
    private var retiresInARow = 0
    private var nextRetireAllowedAtMs = 0L
    private var said: Said? = null

    /**
     * One round trip, and what follows from it (the table of §14.6 with §15.3 and §16.1). Runs on the probe's worker, one at a time.
     * Every unknown keeps the binder: a timeout, a busy slot, an unreadable boot count, a count that could not be saved.
     */
    @Synchronized
    fun probeOnce(env: ProbeEnv, host: IRecorderService): ProbeOutcome {
        val binder = host.asBinder()
        // An unreadable boot count or retire count (a read before first unlock, a throwing store) is "no retire", never a failed probe.
        val boot = runCatching { env.bootCount() }.getOrDefault(-1)
        val saved = if (boot >= 0) runCatching { env.ledger().count(boot) }.getOrNull() else null
        if (saved != null) ShizukuRecorderHealth.onRetiresThisBoot(saved)
        when (val trip = env.roundTrip(host)) {
            is ProbeTrip.Answered -> return onAnswered(binder, trip.recording)
            ProbeTrip.Unknown -> return say(Said.UNKNOWN, ProbeOutcome.UNKNOWN) { SafeLine.of(SetupLines.PROBE_NO_ANSWER) }
            is ProbeTrip.Failed -> Unit
        }
        // A binder that no longer pings is the death path's: it clears and relaunches on its own.
        if (!env.pings(host)) return ProbeOutcome.HOST_GONE
        // While a call is up the call path owns recovery; the next tick after the call probes again.
        if (env.callActive()) return say(Said.DURING_CALL, ProbeOutcome.DURING_CALL) { SafeLine.of(SetupLines.PROBE_DURING_CALL) }
        val answered = lastAnswer
        if (answered != null && answered.binder === binder && answered.recording) {
            return say(Said.LAST_RECORDING, ProbeOutcome.LAST_RECORDING) { SafeLine.of(SetupLines.PROBE_LAST_RECORDING) }
        }
        if (saved == null) return say(Said.NO_BOOT_COUNT, ProbeOutcome.NO_BOOT_COUNT) { SafeLine.of(SetupLines.PROBE_NO_BOOT_COUNT) }
        if (saved >= RETIRE_CAP_PER_BOOT) {
            return say(Said.STOOD_DOWN, ProbeOutcome.STOOD_DOWN) { SafeLine.of(SetupLines.PROBE_STOOD_DOWN) }
        }
        val now = env.nowMs()
        if (now < nextRetireAllowedAtMs) {
            return say(Said.BACKING_OFF, ProbeOutcome.BACKING_OFF) { SafeLine.of(SetupLines.PROBE_BACKING_OFF, Arg.ms(nextRetireAllowedAtMs - now)) }
        }
        return retire(env, host, binder, boot, saved, now)
    }

    private fun onAnswered(binder: IBinder, recording: Boolean): ProbeOutcome {
        lastAnswer = Answer(binder, recording)
        // A healthy answer ends a run of retires and the wait before the next one.
        retiresInARow = 0
        nextRetireAllowedAtMs = 0L
        said = null
        return ProbeOutcome.ANSWERED
    }

    private fun retire(env: ProbeEnv, host: IRecorderService, binder: IBinder, boot: Int, saved: Int, now: Long): ProbeOutcome {
        // Called by the retire under the lock, after every guard and before the destroy: the count reaches storage first (MED-1), and
        // the stamp is made before the host can die (§16.1), so a kill of this process cannot allow more than the cap.
        // Dated at the stamp, not at the probe's start: the lock wait and the at-lock round trip come before it (§16.1, G05-D r1).
        var stampedAtMs = now
        val beforeDestroy = {
            val ok = env.ledger().record(boot)
            if (ok) {
                stampedAtMs = env.nowMs()
                ownRetire = OwnRetire(binder, stampedAtMs)
                ShizukuRecorderHealth.onRetiresThisBoot(saved + 1)
            } else {
                SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.PROBE_LEDGER_WRITE_FAILED))
            }
            ok
        }
        val result = env.retire(host, beforeDestroy)
        if (result != ProbeRetire.RETIRED) {
            SetupLog.i(SetupTag.RECORDER_BACKEND, SafeLine.of(notRetiredLine(result)))
            // Not destroyed: no retire was used.
            return ProbeOutcome.NOT_RETIRED
        }
        retiresInARow++
        nextRetireAllowedAtMs = stampedAtMs + backoffAfter(retiresInARow)
        said = null
        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.PROBE_RETIRED))
        // One rebind by the retire itself, so calls have a fresh host at once; the keep-alive's own relaunch for this death is skipped.
        env.rewarm()
        return ProbeOutcome.RETIRED
    }

    private fun notRetiredLine(result: ProbeRetire): SetupLines = when (result) {
        ProbeRetire.REPLACED -> SetupLines.PROBE_REPLACED
        ProbeRetire.CALL_UP -> SetupLines.PROBE_CALL_UP
        ProbeRetire.RECORDING_AT_LOCK -> SetupLines.PROBE_RECORDING_AT_LOCK
        ProbeRetire.ANSWERED_AT_LOCK -> SetupLines.PROBE_ANSWERED_AT_LOCK
        ProbeRetire.MODE_CHANGED -> SetupLines.PROBE_MODE_CHANGED
        ProbeRetire.LOCK_BUSY -> SetupLines.PROBE_LOCK_BUSY
        ProbeRetire.REFUSED -> SetupLines.PROBE_LEDGER_WRITE_FAILED
        ProbeRetire.RETIRED -> SetupLines.PROBE_RETIRED
    }

    /** One line per down period for [why]: said again only after the host answered (or another cause came up) in between. */
    private inline fun say(why: Said, outcome: ProbeOutcome, line: () -> SafeLine): ProbeOutcome {
        if (said != why) {
            said = why
            SetupLog.w(SetupTag.RECORDER_BACKEND, line())
        }
        return outcome
    }

    /** 2 min after the first retire, 4 after the second, doubling, never more than 6 h (the boot cap stops it first). */
    private fun backoffAfter(retiresInARow: Int): Long {
        var wait = FIRST_BACKOFF_MS
        repeat(retiresInARow - 1) { wait = minOf(wait * 2, MAX_BACKOFF_MS) }
        return minOf(wait, MAX_BACKOFF_MS)
    }

    /**
     * The probe's worker threw (a store read, a settings read): said once per down period, typed, always on. Without it a probe that
     * fails every tick would leave the feature silently dead.
     */
    @Synchronized
    fun onWorkerFailed(t: Throwable) {
        if (said == Said.WORKER_FAILED) return
        said = Said.WORKER_FAILED
        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.PROBE_WORKER_FAILED, Arg.failure(t)))
    }

    /**
     * What the keep-alive does about a recorder death (§16.1): the probe's own retire is not a failure and gets no second relaunch (its
     * rebind is the one); every other death counts as before and is relaunched. Decided here so a test can drive it with a fake clock.
     */
    fun onRecorderDeath(usesAdb: Boolean, binder: IBinder?, nowMs: Long): DeathAction {
        if (usesAdb) return DeathAction.RELAUNCH
        if (isOwnRetireDeath(binder, nowMs)) {
            ShizukuRecorderHealth.onRecorderRetiredByProbe()
            return DeathAction.OWN_RETIRE_REBINDS
        }
        // The host CallVault retired itself (post-update retire): it is still relaunched, but it is not "the phone keeps stopping it".
        if (!ShizukuRecorderHealth.isOurRetireDeath(binder, nowMs)) ShizukuRecorderHealth.onRecorderDied(nowMs)
        return DeathAction.RELAUNCH
    }

    /** True when a recorder death of [binder] at [nowMs] is the retire this probe made itself (§16.1): same binder, soon after. */
    fun isOwnRetireDeath(binder: IBinder?, nowMs: Long): Boolean {
        val own = ownRetire ?: return false
        return binder != null && own.binder === binder && nowMs - own.atMs in 0..OWN_RETIRE_WINDOW_MS
    }

    fun resetForTest() {
        synchronized(this) {
            lastAnswer = null
            ownRetire = null
            retiresInARow = 0
            nextRetireAllowedAtMs = 0L
            said = null
        }
    }

    companion object {
        val shared = ShizukuHostProbe()

        /** At most this many retires per boot, in a row or in total. The text of PROBE_STOOD_DOWN says it (a test holds the two equal). */
        const val RETIRE_CAP_PER_BOOT = 3
        const val FIRST_BACKOFF_MS = 2 * 60_000L
        const val MAX_BACKOFF_MS = 6 * 60 * 60_000L

        /** A death of the retired host's binder this soon after the stamp is the retire's own: the destroy, the stop and the wait for the death. */
        const val OWN_RETIRE_WINDOW_MS =
            RecorderBackend.DESTROY_QUEUE_MS + RecorderBackend.DESTROY_CAP_MS + RecorderBackend.TEARDOWN_TIMEOUT_MS + 2_000L

        /** The bound on the round trip (§14.6). */
        const val ROUND_TRIP_CAP_MS = 1_500L
    }
}
