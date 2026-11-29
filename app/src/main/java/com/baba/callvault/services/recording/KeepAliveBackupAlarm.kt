/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.storage.repair.CaptureClock
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.atomic.AtomicBoolean
import com.baba.callvault.integrations.adb.BoundedName

/**
 * #362 (design G07 §2.3): a check that runs OUTSIDE the keep-alive, for the time it is down and nothing else would look (after
 * two crashes close together Android delays the sticky restart about 30 min; a refused start on a boot where it never ran).
 *
 * - A NON-wakeup, ELAPSED_REALTIME, inexact `AlarmManager.set`: it is delivered at the first natural wake after it is due and
 *   never wakes the CPU itself. No exact-alarm API and no exact-alarm permission. "20 min" therefore means about 20 to 35 min
 *   after the last tick, longer in deep Doze (accepted wording, not a guarantee).
 * - Re-armed by ELAPSED time from the keep-alive's tick ([onTick]: once 15 min of elapsed time passed since the last arm), so
 *   it only fires when the keep-alive did not tick after it was due: dead, frozen, or a wake too short for a tick.
 * - Also armed at every main-process start, on the app-start refusal, on the service's failed startForeground and on the
 *   retry give-up ([arm]); that arm never shortens a pending time, so the back-off survives process starts.
 * - Back-off after a refused delivery: 20 min → 1 h → 3 h → 6 h (cap), keyed by `(BOOT_COUNT, exemption state)`; a new boot,
 *   a changed exemption or a running keep-alive resets it to 20 min.
 * - Cancelled only by [DaemonKeepAliveService.stop] (a user stop, the master switch, a mode switch), never by onDestroy. A
 *   force-stop and a reboot drop it, which is right: a force-stopped app is left stopped; the boot start re-arms it.
 *
 * One writer of `cv_keepalive_backup`: this object, on the keep-alive worker ([KeepAliveStartLog.worker]) with `commit()`.
 * A torn or unreadable value falls back to the shortest delay, never to "no alarm".
 */
internal object KeepAliveBackupAlarm {

    private const val TAG = "CV:KeepAliveBackup"
    const val ACTION = "com.baba.callvault.KEEPALIVE_BACKUP_ALARM"
    private const val REQUEST_CODE = 4741
    private const val MIN = 60_000L
    private const val DAY_MS = 24 * 60 * MIN

    /** The delays after 0, 1, 2 and 3+ refused deliveries in a row. */
    val STEPS_MS = longArrayOf(20 * MIN, 60 * MIN, 180 * MIN, 360 * MIN)

    /** The tick re-arms once this much ELAPSED time passed since the last arm (the alarm is due 5 min after that). */
    const val REARM_AFTER_MS = 15 * MIN


    private const val PREFS = "cv_keepalive_backup"
    private const val KEY_NEXT_AT = "next_at_elapsed"
    private const val KEY_STEP = "step"
    private const val KEY_BOOT = "boot_count"
    private const val KEY_EXEMPT = "exempt_key"
    private const val KEY_ARMED_AT = "armed_at_elapsed"
    private const val KEY_ALIVE_LINE_AT = "alive_line_at_wall"
    private const val KEY_ARM_FAILED = "arm_failed_class"

    /** The class name of the last failed `AlarmManager.set`, while no arm has succeeded since; null otherwise or unreadable. */
    fun armFailure(context: Context): String? = runCatching { prefs(context).getString(KEY_ARM_FAILED, null) }.getOrNull()

    data class State(val nextAtElapsed: Long, val step: Int, val bootCount: Int, val exemptKey: String, val armedAtElapsed: Long)

    private fun sameSpell(stored: State?, boot: Int, key: String): Boolean =
        stored != null && stored.bootCount == boot && stored.exemptKey == key

    /**
     * A process start, a refusal, a failed startForeground, the give-up: never shortens a pending time of the same boot and
     * exemption state (a pending time further away than the longest step cannot be from this boot and is not trusted).
     * An expired or missing entry, or a new boot or key, sets now + 20 min; the step survives an expiry of the same spell.
     */
    fun planArm(stored: State?, now: Long, boot: Int, key: String): State {
        val same = sameSpell(stored, boot, key)
        if (same && stored!!.nextAtElapsed > now && stored.nextAtElapsed - now <= stepMs(STEPS_MS.lastIndex)) return stored.copy(armedAtElapsed = now)
        val step = if (same) stored!!.step.coerceIn(0, STEPS_MS.lastIndex) else 0
        return State(now + stepMs(0), step, boot, key, now)
    }

    /** The keep-alive is running (a tick, a delivery that found it alive, an accepted start): 20 min, back-off reset. */
    fun planHealthy(now: Long, boot: Int, key: String): State = State(now + stepMs(0), 0, boot, key, now)

    /** A delivery whose start was refused: the next step of the back-off (only a tap or the exemption can help now). */
    fun planRefused(stored: State?, now: Long, boot: Int, key: String): State {
        val base = if (sameSpell(stored, boot, key)) stored!!.step.coerceIn(0, STEPS_MS.lastIndex) else 0
        val next = (base + 1).coerceAtMost(STEPS_MS.lastIndex)
        return State(now + stepMs(next), next, boot, key, now)
    }

    /** Whether the tick should re-arm: never armed in this process, or 15 min of elapsed time passed (a sleep counts). */
    fun tickShouldRearm(lastArmedAt: Long, now: Long): Boolean = lastArmedAt == NEVER || now - lastArmedAt >= rearmAfterMs()

    // ---- the debug-only backup_scale fault (§11 E3) ----

    /** Read once per process; always [DebugFaults.NONE] in a release build ([DebugFaults.current] is gated on DEBUG). */
    @Volatile private var faults: DebugFaults.Set? = null
    private val scaleLogged = AtomicBoolean(false)

    private fun faultsNow(): DebugFaults.Set = faults ?: DebugFaults.current().also { faults = it }

    /** [ms] divided by the backup_scale fault of [set] (1..3600, never under 1 s); [ms] itself without the fault. */
    fun scaledFrom(set: DebugFaults.Set, ms: Long): Long {
        if (!set.has(DebugFaults.Fault.BACKUP_SCALE)) return ms
        val scale = set.ms(DebugFaults.Fault.BACKUP_SCALE).coerceIn(1L, MAX_SCALE)
        return (ms / scale).coerceAtLeast(1_000L)
    }

    private const val MAX_SCALE = 3600L

    /** The delay of back-off [step], with the debug scale applied. */
    fun stepMs(step: Int): Long = scaledFrom(faultsNow(), STEPS_MS[step.coerceIn(0, STEPS_MS.lastIndex)])

    /** The tick's re-arm interval, with the debug scale applied. */
    fun rearmAfterMs(): Long = scaledFrom(faultsNow(), REARM_AFTER_MS)

    fun forgetScaleForTest() { faults = null; scaleLogged.set(false) }

    private fun logScaleOnce(context: Context) {
        val set = faultsNow()
        if (!set.has(DebugFaults.Fault.BACKUP_SCALE) || !scaleLogged.compareAndSet(false, true)) return
        log(context, "backup alarm: debug fault backup_scale=${set.ms(DebugFaults.Fault.BACKUP_SCALE).coerceIn(1L, MAX_SCALE)} active (debug build only): every delay is divided")
    }

    private const val NEVER = Long.MIN_VALUE

    /** In-process copy of the last arm time, so the main-looper tick decides without I/O. */
    @Volatile private var lastArmedAt: Long = NEVER
    private val tickQueued = AtomicBoolean(false)

    // ---- entry points (any thread; the work runs on the keep-alive worker) ----

    /** The keep-alive's tick (main looper): no I/O here; a re-arm is queued at most once per 15 min of elapsed time. */
    fun onTick(context: Context, now: Long = SystemClock.elapsedRealtime()) {
        if (!tickShouldRearm(lastArmedAt, now)) return
        if (!tickQueued.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        if (!KeepAliveStartLog.worker { try { rearmHealthy(app) } finally { tickQueued.set(false) } }) tickQueued.set(false)
    }

    /** Arms keeping any pending back-off, unless recording is STOPPED. [why] goes on a failure line only. */
    @LegacyAlwaysOnLine
    fun armAsync(context: Context, why: String) {
        val app = context.applicationContext ?: context
        KeepAliveStartLog.worker { arm(app, why) }
    }

    /** A user stop (or the master switch, or a mode switch): the alarm and its state go. */
    fun cancelAsync(context: Context) {
        val app = context.applicationContext ?: context
        KeepAliveStartLog.worker { cancel(app) }
    }

    /** The keep-alive reached the foreground: a back-off in progress is over. */
    fun onStartedAsync(context: Context) {
        val app = context.applicationContext ?: context
        KeepAliveStartLog.worker {
            val stored = read(app).getOrNull()
            if (stored == null || stored.step > 0) rearmHealthy(app)
        }
    }

    // ---- the work (worker thread) ----

    @LegacyAlwaysOnLine
    internal fun arm(context: Context, why: String, afterAcceptedStart: Boolean = false) {
        if (recordingStopped(context)) return
        val now = SystemClock.elapsedRealtime()
        val boot = CaptureClock.bootCount(context)
        val key = exemptKey(context)
        apply(context, planArm(read(context).getOrNull(), now, boot, key), why, afterAcceptedStart)
    }

    /**
     * Only for a keep-alive that is running and not stopped by the user: a tick queued between stop() and onDestroy, or an
     * onStartedAsync after a stop, must not arm the alarm again after the user's stop (r2 L1).
     */
    internal fun rearmHealthy(context: Context) {
        if (!DaemonKeepAliveService.isRunning || recordingStopped(context)) return
        val now = SystemClock.elapsedRealtime()
        apply(context, planHealthy(now, CaptureClock.bootCount(context), exemptKey(context)), "keep-alive alive")
    }

    internal fun cancel(context: Context) {
        runCatching { alarmManager(context).cancel(pendingIntent(context)) }
            .onFailure { log(context, "backup alarm: could not cancel (${it.javaClass.simpleName})") }
        runCatching { prefs(context).edit().clear().commit() }
        lastArmedAt = NEVER
    }

    /** The receiver's work (worker thread): live state only, then the G08 backup checks. */
    internal fun onDelivered(context: Context, checks: List<BackupCheck> = BackupChecks.checks) {
        handleDelivery(context)
        BackupChecks.runAll(context, checks) { log(context, it) }
    }

    private fun handleDelivery(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (DaemonKeepAliveService.isRunning) {
            rearmHealthy(context)
            aliveLineOncePerDay(context)
            return
        }
        if (recordingStopped(context)) {
            log(context, "backup alarm: keep-alive down, recording is stopped by the user; not starting it and not re-armed")
            runCatching { prefs(context).edit().clear().commit() }
            lastArmedAt = NEVER
            return
        }
        val prefs = runCatching { AppPreferences(context) }.getOrNull()
        val setupDone = runCatching { KeepAlivePolicy.shouldStartAtAppStart(prefs!!.getPrivilegedMode(), prefs.isPrivilegedTransportSetUp()) }.getOrNull()
        if (setupDone == false) {
            log(context, "backup alarm: keep-alive down, setup is not finished; not starting it and not re-armed (the next start arms it)")
            return
        }
        if (com.baba.callvault.server.ModeSwitchRunner.isSwitchRunning()) {
            // Not a refusal (r2): the switch starts the keep-alive at its end. Same step, nothing posted.
            log(context, "backup alarm: keep-alive down while a mode switch runs; the switch starts it, re-armed at the same step")
            arm(context, "a mode switch is running")
            return
        }
        val exempt = KeepAliveAppStartGate.exemptNow(context)
        if (DaemonKeepAliveService.startOnce(context, retryAttempt = 0)) {
            log(context, "backup alarm: keep-alive was down, started (exempt=${exempt ?: "unknown"}${if (setupDone == null) " setup=unknown" else ""})")
            // Accepted is not yet up: the back-off resets only once onStartCommand reached the foreground (onStartedAsync).
            // Until then the step is kept, so a service that fails in onStartCommand still backs off.
            arm(context, "started from the backup alarm", afterAcceptedStart = true)
            return
        }
        KeepAliveDownNotice.evaluateAndPost(context, KeepAliveDownNotice.Trigger.BACKUP_ALARM)
        val next = planRefused(read(context).getOrNull(), now, CaptureClock.bootCount(context), exemptKey(context))
        apply(context, next, "start refused")
        log(context, "backup alarm: keep-alive down, start refused (exempt=${exempt ?: "unknown"}, step=${next.step}, next in ${stepMs(next.step) / MIN} min)")
    }

    private fun aliveLineOncePerDay(context: Context) {
        val wall = System.currentTimeMillis()
        val last = runCatching { prefs(context).getLong(KEY_ALIVE_LINE_AT, 0L) }.getOrDefault(0L)
        if (last in 1..wall && wall - last < DAY_MS) return
        runCatching { prefs(context).edit().putLong(KEY_ALIVE_LINE_AT, wall).commit() }
        log(context, "backup alarm: keep-alive alive")
    }

    private val armFailureLogged = AtomicBoolean(false)
    private val notToldAccepted = AtomicBoolean(false)
    private val notToldRunning = AtomicBoolean(false)

    /** Sets the alarm, then stores the plan; a failure is an always-on line (once per process) and never a crash. */
    @LegacyAlwaysOnLine
    private fun apply(context: Context, state: State, why: String, afterAcceptedStart: Boolean = false) {
        logScaleOnce(context)
        lastArmedAt = state.armedAtElapsed
        val set = runCatching {
            alarmManager(context).set(AlarmManager.ELAPSED_REALTIME, state.nextAtElapsed, pendingIntent(context))
        }
        if (set.isFailure) {
            val cls = set.exceptionOrNull()!!.javaClass.simpleName
            runCatching { prefs(context).edit().putString(KEY_ARM_FAILED, cls).commit() }
            if (armFailureLogged.compareAndSet(false, true)) {
                log(context, "backup alarm: could not arm ($why): $cls; the next tick or process start tries again")
            }
            // Told, never silent (r2 L3, Q25): Home has no keep-alive health card with a cause slot, so the down notice carries
            // it, and its line names the unarmed alarm at every later post. Posted ONLY when the keep-alive is down and no start
            // was just accepted: 4741 says "could not be started", which would be false then (r3). Otherwise one line, and the
            // next tick (which re-arms) checks again.
            when {
                afterAcceptedStart -> if (notToldAccepted.compareAndSet(false, true)) {
                    log(context, "backup alarm: not armed, not told now: a start was just accepted; the next tick re-arms and checks again")
                }
                DaemonKeepAliveService.isRunning -> if (notToldRunning.compareAndSet(false, true)) {
                    log(context, "backup alarm: not armed, not told now: the keep-alive is running; the next tick re-arms and checks again")
                }
                else -> KeepAliveDownNotice.evaluateAndPost(context, KeepAliveDownNotice.Trigger.BACKUP_NOT_ARMED)
            }
            return
        }
        val stored = runCatching {
            prefs(context).edit()
                .putLong(KEY_NEXT_AT, state.nextAtElapsed).putInt(KEY_STEP, state.step).putInt(KEY_BOOT, state.bootCount)
                .putString(KEY_EXEMPT, state.exemptKey).putLong(KEY_ARMED_AT, state.armedAtElapsed).remove(KEY_ARM_FAILED).commit()
        }.getOrDefault(false)
        if (!stored) AppLogger.w(TAG, "Backup alarm armed but its state was not stored; the next arm starts at 20 min")
    }

    internal fun read(context: Context): Result<State?> = runCatching {
        val p = prefs(context)
        if (!p.contains(KEY_NEXT_AT)) null
        else State(p.getLong(KEY_NEXT_AT, 0L), p.getInt(KEY_STEP, 0), p.getInt(KEY_BOOT, -1), p.getString(KEY_EXEMPT, null) ?: "", p.getLong(KEY_ARMED_AT, 0L))
    }

    private fun exemptKey(context: Context): String =
        KeepAliveGiveUp.exemptKey(KeepAliveAppStartGate.exemptNow(context), KeepAliveAppStartGate.canDrawOverlaysNow(context))

    /** Unreadable counts as not stopped, as the start path reads it. */
    private fun recordingStopped(context: Context): Boolean =
        runCatching { AppPreferences(context).getRecordingState() == RecordingState.STOPPED }.getOrDefault(false)

    internal fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, KeepAliveBackupReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun prefs(context: Context) = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun forgetForTest() { lastArmedAt = NEVER; tickQueued.set(false); armFailureLogged.set(false); notToldAccepted.set(false); notToldRunning.set(false); forgetScaleForTest() }

    @LegacyAlwaysOnLine
    private fun log(context: Context, line: String) {
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }
}

/**
 * The backup alarm's broadcast (not exported). The work runs on the keep-alive worker under `goAsync`, never on main.
 */
class KeepAliveBackupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != KeepAliveBackupAlarm.ACTION) return
        val app = context.applicationContext ?: context
        val pending = goAsync()
        val queued = KeepAliveStartLog.worker {
            try { KeepAliveBackupAlarm.onDelivered(app) } finally { pending.finish() }
        }
        if (!queued) pending.finish()
    }
}

/**
 * One check that rides the backup alarm (appendix A: G08 adds RecordingRiskNotice here instead of a second periodic job).
 * Each check is run guarded, bounded to [BackupChecks.CAP_MS] and logged; it gates its own frequency.
 */
fun interface BackupCheck {
    fun run(context: Context)
}

/** The ordered list of [BackupCheck]s. EMPTY in G07-A: the host only; G08 adds the first check. */
internal object BackupChecks {
    const val CAP_MS = 2_000L

    val checks: List<BackupCheck> = emptyList()

    @LegacyAlwaysOnLine
    fun runAll(context: Context, checks: List<BackupCheck>, log: (String) -> Unit) {
        checks.forEachIndexed { index, check ->
            // BoundedCall's own lines carry exception messages: debug log only; the always-on lines below carry class names.
            val name = "backup check ${index + 1} (${check.javaClass.simpleName})"
            when (val result = BoundedCall.run(BoundedName.BACKUP_CHECK, CAP_MS, { AppLogger.d("CV:KeepAliveBackup", it.render()) }, slot = index.toString()) { check.run(context) }) {
                is BoundedResult.Done, BoundedResult.NoValue -> Unit
                BoundedResult.TimedOut -> log("backup alarm: $name took longer than ${CAP_MS / 1000} s; gave up waiting, the next checks go on")
                BoundedResult.Busy -> log("backup alarm: $name is still running from an earlier delivery; skipped")
                is BoundedResult.Threw -> log("backup alarm: $name failed: ${result.error.javaClass.simpleName}")
            }
        }
    }
}
