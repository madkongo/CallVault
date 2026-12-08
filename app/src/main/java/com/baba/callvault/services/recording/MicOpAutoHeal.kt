/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.HeldCapturesFact
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.services.recording.MicOpHealPolicy.Decision
import com.baba.callvault.services.recording.RecorderHealthText.empty
import com.baba.callvault.services.recording.RecorderHealthText.line
import com.baba.callvault.services.recording.RecorderHealthText.word
import com.baba.callvault.server.RespawnHandshake
import com.baba.callvault.server.StrayReleaseReport
import com.baba.callvault.server.SuccessorArrival
import com.baba.callvault.server.SuccessorSpawn
import com.baba.callvault.server.SuccessorWait
import com.baba.callvault.server.TimedOutCleanup
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.diagnostics.MicOpReport
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines as M
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clears a microphone indicator left stuck after a call, and keeps the recorder up while doing it (owner decision
 * 2026-11-23, GitHub #92): leaving the mic stuck and ending the recorder with no way back are both unacceptable.
 *
 * When AudioFlinger invalidates a capture mid-call (`CBLK_INVALID`), the shell uid's RECORD_AUDIO op from the
 * invalidated capture keeps running after the call (see `docs/dev-notes/2026-09-05-stuck-mic-case-file.md`). After a
 * call ends this looks, and if the op is still running with nothing recording, [MicOpHealRunner] works through
 * [MicOpHealPolicy.nextStep]: release every capture in the recorder, then (standalone) have the recorder start its own
 * successor with no ADB, or (Shizuku) the existing replace path. Every branch is written to the always-on log with the
 * prefix `mic heal:`, so a report shows what happened with debug logging off.
 *
 * A capture can also stay held with its op already stopped (BabApps #414, GH #77, OnePlus 13): the recorder's registry or its
 * held handoff record, or the app's handoff proxy. With no op that used to read as NOTHING_HELD and the heal settled; now it
 * is [Decision.RELEASE_STRAY]: the same in-place release, nothing ended unless it fails.
 */
object MicOpAutoHeal {

    private const val TAG = "CV:MicOpHeal"

    /** Long enough for the end-of-call teardown to finish and for Android to update the op. */
    private const val SETTLE_MS = 8_000L

    private const val POLL_MS = 250L

    @Volatile
    private var lastHealAtMs: Long? = null

    /** Holds a respawn off after any attempt (10 min, doubling to 2 h on failures). */
    @Volatile
    private var respawnBackoff = RespawnBackoff()

    /** Whether [respawnBackoff] was filled from the stored wait yet: the in-memory one starts empty at every process start. */
    @Volatile
    private var backoffRestored = false

    private const val BACKOFF_PREFS = "mic_heal_backoff"
    private const val BACKOFF_KEY = "respawn"

    /**
     * The respawn wait is kept across process restarts (commit, off the main thread: this runs on the heal's own thread): a phone
     * that kills the app often must not start a respawn after every restart. Wall clock, since the monotonic one restarts.
     */
    private fun restoreBackoff(context: Context) {
        if (backoffRestored) return
        backoffRestored = true
        val stored = runCatching { context.getSharedPreferences(BACKOFF_PREFS, Context.MODE_PRIVATE).getString(BACKOFF_KEY, null) }.getOrNull()
        respawnBackoff.restoreFrom(stored, SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }

    private fun persistBackoff(context: Context) {
        val text = respawnBackoff.export(SystemClock.elapsedRealtime(), System.currentTimeMillis()) ?: return
        runCatching { context.getSharedPreferences(BACKOFF_PREFS, Context.MODE_PRIVATE).edit().putString(BACKOFF_KEY, text).commit() }
            .onFailure { record(context, SafeLine.of(M.CK_WAIT_NOT_SAVED, Arg.failure(it))) }
    }

    /** This object is process-wide state; a test starts from a clean one. */
    internal fun resetForTest() {
        respawnBackoff = RespawnBackoff()
        backoffRestored = false
        lastHealAtMs = null
        pending.clear()
        IdleStrayCheck.resetForTest()
    }

    /** One check at a time: a carrier and a VoIP recording ending together need one look, not two. */
    private val scheduled = AtomicBoolean(false)

    /** The check that was refused for lack of a way back, waiting for one to appear. See [MicOpHealPolicy.staysPending]. */
    private val pending = MicOpHealPolicy.Pending()

    /** After Wi-Fi joins or Wireless debugging goes on, give the network and adbd a moment before looking again. */
    private const val RECHECK_SETTLE_MS = 4_000L

    /**
     * Re-runs a check that was refused with NO_WAY_BACK, when something that could give it a way back happened: Wi-Fi
     * joined, Wireless debugging went on, or the screen came on. Does nothing when no check is pending, so callers
     * may call it on every such event.
     */
    fun onWayBackMayHaveAppeared(context: Context, trigger: MicOpHealPolicy.Trigger) {
        if (!pending.isPending) return
        val what = pending.take(SystemClock.elapsedRealtime()) ?: return
        AppLogger.i(TAG, "re-checking the microphone after $what: $trigger")
        schedule(context.applicationContext, what, if (trigger == MicOpHealPolicy.Trigger.SCREEN_ON) 1_000L else RECHECK_SETTLE_MS)
    }

    /**
     * The no-call look for a stray (BabApps #396): on the keep-alive idle tick, never during a call, at most once per
     * [IdleStrayCheck.MIN_GAP_MS]. It only SAYS what it found, in one always-on line naming the holder; it releases, heals and restarts nothing
     * (the heal policy is unchanged). Runs on the caller's worker thread, never the main looper; an unreadable answer says nothing.
     */
    internal fun checkIdle(context: Context) {
        if (callOrRecordingActive(context) || scheduled.get()) return
        if (!IdleStrayCheck.claimRead(SystemClock.elapsedRealtime())) return
        val held = recorderMicOps(context)
        val captures = readHeldCaptures()
        val proxyHeld = HandoffReceiver.holdsCapture()
        // Asked again after the reads: a call that began meanwhile makes this look stale, so it says nothing.
        val verdict = IdleStrayCheck.decide(
            callOrRecordingActive = callOrRecordingActive(context), healCheckScheduled = scheduled.get(),
            opsHeld = held?.size, captures = captures, appProxyHeld = proxyHeld,
        )
        val holders = held.orEmpty().map { Arg.pkg(it.pack) }
        val finding: SafeLine? = when (verdict) {
            IdleStrayCheck.Verdict.OP_WITHOUT_OUR_CAPTURE ->
                SafeLine.of(M.ID_OP_ALONE, Arg.count(held!!.size), Arg.list(holders, com.baba.callvault.utils.safelog.ListSep.COMMA))
            IdleStrayCheck.Verdict.CAPTURE_WITHOUT_OP ->
                SafeLine.of(M.ID_CAPTURE_ALONE, Arg.line(captures!!.line()), Arg.flag(proxyHeld))
            IdleStrayCheck.Verdict.OP_AND_CAPTURE ->
                SafeLine.of(M.ID_BOTH, Arg.count(held!!.size), Arg.line(captures!!.line()), Arg.flag(proxyHeld))
            else -> null
        }
        // The same finding is said once; a clean look forgets it, so the same stray appearing again is said again. An unknown or not-idle look changes nothing.
        val key = when (verdict) {
            IdleStrayCheck.Verdict.CLEAN -> null
            IdleStrayCheck.Verdict.OP_WITHOUT_OUR_CAPTURE, IdleStrayCheck.Verdict.CAPTURE_WITHOUT_OP, IdleStrayCheck.Verdict.OP_AND_CAPTURE ->
                verdict.name + ":" + held.orEmpty().joinToString(",") { it.pack + "@" + it.startedAt } + ":" + (captures?.encode() ?: "")
            else -> return
        }
        if (IdleStrayCheck.shouldLog(key) && finding != null) record(context, finding)
    }

    /** Looks for a stuck indicator shortly after [what] ended, on a background thread. */
    fun scheduleAfterCall(context: Context, what: CheckAfter) = schedule(context.applicationContext, what, SETTLE_MS)

    private fun schedule(app: Context, what: CheckAfter, delayMs: Long) {
        if (!scheduled.compareAndSet(false, true)) {
            AppLogger.d(TAG, "a check is already scheduled; not adding one for $what")
            return
        }
        Thread {
            try {
                Thread.sleep(delayMs)
                checkAndHeal(app, what)
            } catch (t: Throwable) {
                // The always-on log, not logcat only: a check that threw is exactly what a report must show.
                record(app, SafeLine.of(M.CK_CHECK_FAILED, what.arg(), Arg.failure(t)))
            } finally {
                scheduled.set(false)
            }
        }.apply { isDaemon = true; name = "cv-micop-heal" }.start()
    }

    internal fun checkAndHeal(context: Context, what: CheckAfter) {
        val prefs = AppPreferences(context)
        val shizuku = prefs.getPrivilegedMode().needsShizuku
        val held = recorderMicOps(context)
        if (held == null) {
            record(context, SafeLine.of(M.CK_UNREADABLE, what.arg()))
            return
        }

        // A capture can stay held with its op stopped (BabApps #414): the recorder's own books and the app's handoff proxy say so.
        val captures = readHeldCaptures()
        val proxyHeld = HandoffReceiver.holdsCapture()
        val decision = MicOpHealPolicy.decide(
            shellMicOpsHeld = held.size,
            callOrRecordingActive = callOrRecordingActive(context),
            lastHealAtMs = lastHealAtMs,
            nowMs = SystemClock.elapsedRealtime(),
            strayCapturesHeld = captures?.strayCount ?: 0,
            appProxyHeld = proxyHeld,
        )
        record(context, checkResult(what, shizuku, held, captures, proxyHeld, decision))
        if (decision == Decision.NOTHING_HELD) settle(context, null)
        if (decision != Decision.HEAL && decision != Decision.RELEASE_STRAY) {
            pending.clear()
            return
        }

        // Only Shizuku mode needs a way back (its replace path); the standalone recorder respawns itself with no ADB.
        val canRelaunch = shizuku && MicOpHealPolicy.canRelaunchShizuku(RecorderBackend.shizukuStatus(context) == ShizukuStatus.READY)
        val inputs = if (shizuku) line(M.CK_INPUTS_SHIZUKU, Arg.flag(canRelaunch)) else word(M.CK_INPUTS_STANDALONE)
        record(context, SafeLine.of(if (decision == Decision.RELEASE_STRAY) M.CK_RELEASE_STRAY else M.CK_HEAL, Arg.flag(canRelaunch), inputs))

        restoreBackoff(context)
        val strayOnly = decision == Decision.RELEASE_STRAY
        val result = MicOpHealRunner(RealPorts(context, shizuku)).run(
            shizuku, canRelaunch, respawnBlockedForMs = respawnBackoff.remainingMs(SystemClock.elapsedRealtime()), strayOnly = strayOnly,
        )
        if (result.respawnAttempted) {
            respawnBackoff.noteAttempt(SystemClock.elapsedRealtime(), cleared = result.outcome == HealResult.Outcome.CLEARED)
            persistBackoff(context)
        }
        if (result.replacedProcess) lastHealAtMs = SystemClock.elapsedRealtime()
        when (result.outcome) {
            HealResult.Outcome.CLEARED -> {
                pending.clear()
                settle(context, null)
                // With no op running there was no indicator to clear: say what was done, not more.
                val clearedBy = result.clearedBy?.let { Arg.code(it) } ?: empty()
                record(context, SafeLine.of(if (strayOnly) M.CK_STRAYS_RELEASED else M.CK_INDICATOR_CLEAR, clearedBy))
            }
            HealResult.Outcome.CALL_STARTED -> {
                pending.clear()
                record(context, SafeLine.of(M.CK_CALL_STARTED))
            }
            HealResult.Outcome.FAILED -> {
                settle(context, result.failure)
                val why = result.message?.let { Arg.line(it.line()) } ?: empty()
                record(context, SafeLine.of(if (strayOnly) M.CK_STRAYS_FAILED else M.CK_INDICATOR_FAILED, why))
                if (result.failure != null && MicOpHealPolicy.staysPending(result.failure)) {
                    pending.set(what, if (result.failure == MicOpHealPolicy.FailureKind.STRAYS_REMAIN) SystemClock.elapsedRealtime() else null)
                    record(context, SafeLine.of(M.CK_PENDING))
                } else {
                    pending.clear()
                }
            }
        }
    }

    /** The always-on log (it reaches a report with debug logging off): one line per branch, prefixed. */
    private fun record(context: Context, line: SafeLine) = CallEndLog.record(context, SafeLine.of(M.MH_LINE, Arg.line(line)))

    /** The line of one check: what the recorder's microphone ops, its own books and the app's proxy said, and what was decided. */
    private fun checkResult(
        what: CheckAfter,
        shizuku: Boolean,
        held: List<MicOpReport.HeldOp>,
        captures: HeldCapturesFact?,
        proxyHeld: Boolean,
        decision: Decision,
    ): SafeLine {
        val mode = if (shizuku) word(M.CK_SHIZUKU_MARK) else empty()
        val since = if (held.isEmpty()) empty() else line(M.CK_SINCE, MicHealText.sinceList(held.map { it.startedAt }))
        val rest = arrayOf(Arg.flag(proxyHeld), Arg.code(decision))
        return if (captures == null) SafeLine.of(M.CK_RESULT_NOT_SAID, what.arg(), mode, Arg.count(held.size), since, *rest)
        else SafeLine.of(M.CK_RESULT, what.arg(), mode, Arg.count(held.size), since, Arg.line(captures.line()), *rest)
    }

    /** The heal's steps over the live recorder binder and the app's own state. */
    private class RealPorts(private val context: Context, private val shizuku: Boolean) : MicOpHealPorts {
        override fun callActive(): Boolean = callOrRecordingActive(context)

        override fun heldOps(): List<String>? = recorderMicOps(context)?.map { it.startedAt }

        override fun strayHeld(): Int = (readHeldCaptures()?.strayCount ?: 0) + if (HandoffReceiver.holdsCapture()) 1 else 0

        override fun releaseInPlace(): StrayReleaseReport? {
            val service = RecorderConnection.service ?: return null
            val line = runCatching { service.releaseStrayCaptures() }.getOrElse {
                record(context, SafeLine.of(M.PT_RELEASE_FAILED, Arg.failure(it)))
                return null
            }
            return StrayReleaseReport.decode(line)
        }

        override fun respawn(): RespawnOutcome = respawnRecorder(context)

        override fun shizukuReplace(): Boolean {
            val service = RecorderConnection.service ?: run {
                AppLogger.w(TAG, "the Shizuku recorder went away before the heal; nothing to replace")
                return false
            }
            if (!RecorderBackend.retireShizukuService(com.baba.callvault.server.DropReasons.micStayedOn(), host = service)) {
                record(context, SafeLine.of(M.PT_SHIZUKU_RECORDING))
                return false
            }
            if (!RecorderBackend.ensureRunning(context)) {
                record(context, SafeLine.of(M.PT_SHIZUKU_NOT_BACK))
                return false
            }
            return true
        }

        override fun releaseAppSide(): AppSideOutcome {
            val out = com.baba.callvault.services.recording.handoff.HandoffReceiver.releaseLeftover(callActive = callOrRecordingActive(context))
            // The heal stopped the app's own session, which the engine's release never reaches: its file goes to the rescue.
            if (out.stoppedStaleLive) {
                val late = com.baba.callvault.services.recording.handoff.HandoffReceiver.takeLateEncoder()
                runCatching { OwnCaptureHandOver.handOver(OwnCaptureEnv(context), out.file, late, direct = out.direct) }
                    .onFailure { record(context, SafeLine.of(M.PT_HANDOVER_FAILED, Arg.failure(it))) }
            }
            return AppSideOutcome(out.noteLine, out.captureStillRunning)
        }

        override fun log(line: SafeLine) = record(context, line)
    }

    /** How long the old recorder gets to be replaced by its successor before the heal reports it did not start. */
    private const val SUCCESSOR_WAIT_MS = 10_000L

    /** Let Android update the microphone op after the old process ended. */
    private const val SUCCESSOR_SETTLE_MS = 500L

    /** How long a swap already in progress at the timeout is waited for. */
    private const val SWAP_WAIT_MS = 5_000L

    /**
     * Asks the recorder to start its successor (no ADB) and waits for it to take over. The provider ends the old recorder
     * when the successor's binder arrives with this call's nonce ([SuccessorArrival]); if it does not arrive in
     * [SUCCESSOR_WAIT_MS] the old recorder keeps running, untouched.
     */
    internal fun respawnRecorder(context: Context): RespawnOutcome {
        val old = RecorderConnection.service ?: return RespawnOutcome(RespawnOutcome.Kind.REFUSED, word(M.RW_NO_RECORDER))
        val oldBinder = old.asBinder()
        val nonce = newNonce()
        RespawnHandshake.shared.expect(nonce)
        val sentAt = SystemClock.elapsedRealtime()
        record(context, SafeLine.of(M.RS_ASKING, Arg.key(nonce), Arg.apkPath(context.applicationInfo.sourceDir)))
        val answer = runCatching { old.respawnSuccessor(context.applicationInfo.sourceDir, nonce) }.getOrElse {
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.REFUSED, line(M.RW_CALL_FAILED, Arg.failure(it)))
        }
        if (answer == null) {
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.UNSUPPORTED, word(M.RW_OLDER_BUILD))
        }
        if (SuccessorSpawn.isStaleApkRefusal(answer)) {
            // Not a respawn that failed: a recorder left by an older build, which the update/start path replaces as before.
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.STALE_APK, MicHealText.answer(answer))
        }
        if (!answer.startsWith("started")) {
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.REFUSED, MicHealText.answer(answer))
        }
        val arrivedMs = SuccessorWait.await(
            timeoutMs = SUCCESSOR_WAIT_MS,
            pollMs = POLL_MS,
            now = SystemClock::elapsedRealtime,
            sleep = { Thread.sleep(it) },
        ) {
            val now = RecorderConnection.service?.asBinder()
            now != null && now !== oldBinder && runCatching { now.isBinderAlive }.getOrDefault(false)
        }
        if (arrivedMs == null) {
            // A successor that arrives late has no nonce to be taken with (it is refused and exits). Only when the nonce was
            // really withdrawn is a recorder cleared; if the provider already consumed it, it is mid-swap: wait for it.
            TimedOutCleanup.run(
                cancel = { RespawnHandshake.shared.cancel() },
                killLateSuccessor = { old.killStaleRecorders() },
                awaitSwap = { SuccessorWait.await(SWAP_WAIT_MS, POLL_MS, SystemClock::elapsedRealtime, { Thread.sleep(it) }) { !SuccessorArrival.swapping } },
                log = { record(context, SafeLine.of(M.RS_TIMEOUT, Arg.line(it))) },
            )
            val now = RecorderConnection.service?.asBinder()
            if (now == null || now === oldBinder || !runCatching { now.isBinderAlive }.getOrDefault(false)) {
                return RespawnOutcome(RespawnOutcome.Kind.TIMED_OUT, MicHealText.noSuccessor(SUCCESSOR_WAIT_MS, answer))
            }
            // The swap finished while we were giving up: the successor is the recorder now.
            record(context, SafeLine.of(M.RS_LATE_ARM))
        }
        Thread.sleep(SUCCESSOR_SETTLE_MS)
        return RespawnOutcome(
            RespawnOutcome.Kind.ARRIVED,
            MicHealText.arrived(SystemClock.elapsedRealtime() - sentAt, arrivedMs, answer, runCatching { oldBinder.isBinderAlive }.getOrDefault(false)),
        )
    }

    private fun newNonce(): String {
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Records how the heal ended ([failure] null = clear), keeps it across restarts, and tells the user only what they can act
     * on ([MicHealProblem]): Home shows it with "Check again"; a notification only when another process holds the microphone.
     */
    private fun settle(context: Context, failure: MicOpHealPolicy.FailureKind?) {
        runCatching {
            val prefs = AppPreferences(context)
            val state = MicHealProblem.next(MicHealProblem.decode(prefs.getMicHealProblem()), failure)
            prefs.setMicHealProblem(MicHealProblem.encode(state).ifEmpty { null })
            if (MicHealProblem.notifies(state)) SilentFailureNotifier.warnMicHeldByOther(context)
            else SilentFailureNotifier.clearMicHeldByOther(context)
            record(context, SafeLine.of(M.CK_PROBLEM_STATE, MicHealText.problemState(state), MicHealProblem.shown(state)?.let { Arg.code(it) } ?: word(M.CK_PROBLEM_NONE)))
        }.onFailure { record(context, SafeLine.of(M.CK_PROBLEM_NOT_SAVED, Arg.failure(it))) }
    }

    /** "Check again" on Home: runs the check now, in the background. */
    fun checkAgain(context: Context) = schedule(context.applicationContext, CheckAfter.MANUAL, 0L)

    /**
     * The running microphone ops of the uid the recorder runs as, read through it, or null when they could not be
     * read. Usually the shell (2000); root (0) when Shizuku runs as root, as on a Samsung S24 Ultra report.
     *
     * Read ONLY with the source-filtered "appops_mic" (`dumpsys appops --op RECORD_AUDIO`): the unfiltered dump holds
     * AppOpsService's global lock for seconds on some phones (BabApps #543, GitHub #97), so there is no fallback to it. A failed
     * read, or an answer that is not an appops dump, is UNKNOWN (null), never an empty list ("nothing held"), and says why in one
     * always-on line. No recorder at all is not a failed read and says nothing here (the caller's own line covers it).
     */
    private fun recorderMicOps(context: Context): List<MicOpReport.HeldOp>? {
        val service = RecorderConnection.service ?: return null
        val uid = runCatching { service.hostUid().toString() }.getOrDefault(MicOpReport.SHELL_UID)
        val answer = runCatching { service.diagnosticDump("appops_mic", null) }
        val failure = answer.exceptionOrNull()
        if (failure != null) {
            record(context, SafeLine.of(M.CK_OPS_READ_FAILED, Arg.failure(failure)))
            return null
        }
        val held = MicOpReport.heldMicOpsOrNull(answer.getOrNull())
        if (held == null) {
            record(context, SafeLine.of(M.CK_OPS_READ_FAILED, word(if (answer.getOrNull().isNullOrBlank()) M.CK_OPS_NO_ANSWER else M.CK_OPS_NOT_A_DUMP)))
            return null
        }
        return held.filter { it.uid == uid }
    }

    /** What the recorder's own books say it still holds, or null when it cannot say (no recorder, or an older build): unknown, not zero. */
    private fun readHeldCaptures(): HeldCapturesFact? {
        val service = RecorderConnection.service ?: return null
        return HeldCapturesFact.decode(runCatching { service.diagnosticDump(HeldCapturesFact.DUMP_KEY, null) }.getOrNull())
    }

    /** Any call in progress or ringing, app calls included (review C54); see [CallActivity]. */
    private fun callOrRecordingActive(context: Context): Boolean = CallActivity.isActive(context)

    /** The phone side of [OwnCaptureHandOver]: the call log, the call-end time, and the two rescue queues. */
    private class OwnCaptureEnv(private val context: Context) : OwnCaptureHandOver.Env {
        private val orphan = OrphanRecorderSession.environmentFor(context)
        override fun callLoggedAfter(sinceMillis: Long) = orphan.callLoggedAfter(sinceMillis)
        override fun callEndedAt() = orphan.callEndedAt()
        override fun now() = System.currentTimeMillis()
        override fun scheduleRescueNow(file: java.io.File) = orphan.scheduleRescueNow(file)
        override fun scheduleRescue() = orphan.scheduleRescue()
        override fun finishWaiting(file: java.io.File, name: String, mimeType: String) =
            com.baba.callvault.system.storage.WaitingRecordings.finish(context, file, name, mimeType, com.baba.callvault.system.storage.WaitingRecordings.Kind.PHONE_CALL)
        /**
         * The own-publish ledger, then its drain: no blocking call on the heal thread, and the drain reads the document's own name, size
         * and time (an unreadable one stays queued, a gone one is dropped). The file is never touched here.
         */
        override fun catalogueDirect(output: OwnCaptureHandOver.DirectOutput): Boolean {
            val queued = com.baba.callvault.data.recordings.OwnPublishLedger.append(
                context, output.displayName, com.baba.callvault.data.recordings.db.RecordingOrigin.RESCUED, output.uri.toString(),
            )
            if (queued) com.baba.callvault.data.recordings.OwnPublishDrain.schedule(context)
            return queued
        }
        override fun recordLine(line: SafeLine) = record(context, line)
    }
}
