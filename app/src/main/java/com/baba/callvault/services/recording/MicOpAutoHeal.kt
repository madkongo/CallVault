/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.HeldCapturesFact
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.services.recording.MicOpHealPolicy.Decision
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
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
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
            .onFailure { record(context, "could not save the respawn wait: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(it)}") }
    }

    /** This object is process-wide state; a test starts from a clean one. */
    internal fun resetForTest() {
        respawnBackoff = RespawnBackoff()
        backoffRestored = false
        lastHealAtMs = null
        pending.clear()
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

    /** Looks for a stuck indicator shortly after [what] ended, on a background thread. */
    @LegacyAlwaysOnLine
    fun scheduleAfterCall(context: Context, what: String) = schedule(context.applicationContext, what, SETTLE_MS)

    @LegacyAlwaysOnLine
    private fun schedule(app: Context, what: String, delayMs: Long) {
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
                record(app, "check after $what failed: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(t)}")
            } finally {
                scheduled.set(false)
            }
        }.apply { isDaemon = true; name = "cv-micop-heal" }.start()
    }

    @LegacyAlwaysOnLine
    internal fun checkAndHeal(context: Context, what: String) {
        val prefs = AppPreferences(context)
        val shizuku = prefs.getPrivilegedMode().needsShizuku
        val held = recorderMicOps()
        if (held == null) {
            record(context, "after $what: could not read the microphone app-op; leaving it")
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
        record(
            context,
            "after $what${if (shizuku) " (Shizuku)" else ""}: ${held.size} recorder microphone op(s) running" +
                (if (held.isEmpty()) "" else " (since ${held.joinToString { it.startedAt }})") +
                ", registered capture(s) in the recorder: ${captures?.describe() ?: "unknown"}" +
                ", app handoff proxy held=$proxyHeld → $decision",
        )
        if (decision == Decision.NOTHING_HELD) settle(context, null)
        if (decision != Decision.HEAL && decision != Decision.RELEASE_STRAY) {
            pending.clear()
            return
        }

        // Only Shizuku mode needs a way back (its replace path); the standalone recorder respawns itself with no ADB.
        val canRelaunch = shizuku && MicOpHealPolicy.canRelaunchShizuku(RecorderBackend.shizukuStatus(context) == ShizukuStatus.READY)
        val inputs = if (shizuku) "shizukuReady=$canRelaunch" else "standalone: no way back needed"
        if (decision == Decision.RELEASE_STRAY) {
            record(context, "no microphone op is running but a capture is still held with nothing recording: releasing it in place; one that cannot be released is left and checked again, and the recorder is never restarted for it (canRelaunch=$canRelaunch [$inputs])")
        } else {
            record(context, "microphone indicator stuck with nothing recording: healing (canRelaunch=$canRelaunch [$inputs])")
        }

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
                record(context, if (strayOnly) "captures released (${result.clearedBy})" else "the microphone indicator is clear (${result.clearedBy})")
            }
            HealResult.Outcome.CALL_STARTED -> {
                pending.clear()
                record(context, "a call started during the heal; stopped. The check runs again after that call")
            }
            HealResult.Outcome.FAILED -> {
                settle(context, result.failure)
                record(context, if (strayOnly) "the captures could not be released: ${result.message}" else "the microphone indicator could not be cleared: ${result.message}")
                if (result.failure != null && MicOpHealPolicy.staysPending(result.failure)) {
                    pending.set(what, if (result.failure == MicOpHealPolicy.FailureKind.STRAYS_REMAIN) SystemClock.elapsedRealtime() else null)
                    record(context, "keeping the check pending: it runs again when Wi-Fi joins, Wireless debugging goes on, or the screen comes on")
                } else {
                    pending.clear()
                }
            }
        }
    }

    /** The always-on log (it reaches a report with debug logging off): one line per branch, prefixed. */
    @LegacyAlwaysOnLine
    private fun record(context: Context, line: String) = CallEndLog.record(context, "mic heal: $line")

    /** The heal's steps over the live recorder binder and the app's own state. */
    private class RealPorts(private val context: Context, private val shizuku: Boolean) : MicOpHealPorts {
        override fun callActive(): Boolean = callOrRecordingActive(context)

        override fun heldOps(): List<String>? = recorderMicOps()?.map { it.startedAt }

        override fun strayHeld(): Int = (readHeldCaptures()?.strayCount ?: 0) + if (HandoffReceiver.holdsCapture()) 1 else 0

        override fun releaseInPlace(): StrayReleaseReport? {
            val service = RecorderConnection.service ?: return null
            val line = runCatching { service.releaseStrayCaptures() }.getOrElse {
                record(context, "releaseStrayCaptures failed: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(it)}")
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
                record(context, "the Shizuku recorder is recording; leaving it")
                return false
            }
            if (!RecorderBackend.ensureRunning(context)) {
                record(context, "the Shizuku recorder did not come back; the next start will try again")
                return false
            }
            return true
        }

        override fun releaseAppSide(): AppSideOutcome {
            val out = com.baba.callvault.services.recording.handoff.HandoffReceiver.releaseLeftover(callActive = callOrRecordingActive(context))
            // The heal stopped the app's own session, which the engine's release never reaches: its file goes to the rescue.
            if (out.stoppedStaleLive) {
                val late = com.baba.callvault.services.recording.handoff.HandoffReceiver.takeLateEncoder()
                runCatching { OwnCaptureHandOver.handOver(OwnCaptureEnv(context), out.file, late) }
                    .onFailure { record(context, "own capture stopped; the hand-over of its file failed: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(it)}") }
            }
            return AppSideOutcome(out.note, out.captureStillRunning)
        }

        @LegacyAlwaysOnLine
        override fun log(line: String) = record(context, line)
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
        val old = RecorderConnection.service ?: return RespawnOutcome(RespawnOutcome.Kind.REFUSED, "no recorder is connected")
        val oldBinder = old.asBinder()
        val nonce = newNonce()
        RespawnHandshake.shared.expect(nonce)
        val sentAt = SystemClock.elapsedRealtime()
        record(context, "respawn: asking the recorder for a successor (nonce $nonce, apk ${context.applicationInfo.sourceDir})")
        val answer = runCatching { old.respawnSuccessor(context.applicationInfo.sourceDir, nonce) }.getOrElse {
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.REFUSED, "the call failed: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(it)}")
        }
        if (answer == null) {
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.UNSUPPORTED, "this recorder is from an older build")
        }
        if (SuccessorSpawn.isStaleApkRefusal(answer)) {
            // Not a respawn that failed: a recorder left by an older build, which the update/start path replaces as before.
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.STALE_APK, answer)
        }
        if (!answer.startsWith("started")) {
            RespawnHandshake.shared.cancel()
            return RespawnOutcome(RespawnOutcome.Kind.REFUSED, answer)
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
                log = { record(context, "respawn timeout: $it") },
            )
            val now = RecorderConnection.service?.asBinder()
            if (now == null || now === oldBinder || !runCatching { now.isBinderAlive }.getOrDefault(false)) {
                return RespawnOutcome(RespawnOutcome.Kind.TIMED_OUT, "no successor within ${SUCCESSOR_WAIT_MS} ms; the old recorder ($answer) keeps running")
            }
            // The swap finished while we were giving up: the successor is the recorder now.
            record(context, "respawn: the successor armed just after the wait ended; taking it")
        }
        Thread.sleep(SUCCESSOR_SETTLE_MS)
        return RespawnOutcome(
            RespawnOutcome.Kind.ARRIVED,
            "after ${SystemClock.elapsedRealtime() - sentAt} ms (arrival wait $arrivedMs ms); old recorder ($answer) binder alive=${runCatching { oldBinder.isBinderAlive }.getOrDefault(false)}",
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
            record(context, "problem state: ${MicHealProblem.encode(state).ifEmpty { "none" }} shown=${MicHealProblem.shown(state)}")
        }.onFailure { record(context, "could not save the problem state: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(it)}") }
    }

    /** "Check again" on Home: runs the check now, in the background. */
    fun checkAgain(context: Context) = schedule(context.applicationContext, "a manual check", 0L)

    /**
     * The running microphone ops of the uid the recorder runs as, read through it, or null when they could not be
     * read. Usually the shell (2000); root (0) when Shizuku runs as root, as on a Samsung S24 Ultra report.
     */
    private fun recorderMicOps(): List<MicOpReport.HeldOp>? {
        val service = RecorderConnection.service ?: return null
        val uid = runCatching { service.hostUid().toString() }.getOrDefault(MicOpReport.SHELL_UID)
        val dump = runCatching { service.diagnosticDump("appops_mic", null) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching { service.diagnosticDump("appops_all", null) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return null
        return MicOpReport.heldMicOps(dump).filter { it.uid == uid }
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
        @LegacyAlwaysOnLine
        override fun finishWaiting(file: java.io.File, name: String, mimeType: String) =
            com.baba.callvault.system.storage.WaitingRecordings.finish(context, file, name, mimeType, com.baba.callvault.system.storage.WaitingRecordings.Kind.PHONE_CALL)
        @LegacyAlwaysOnLine
        override fun record(line: String) = record(context, line)
    }
}
