/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.battery

import android.content.Context
import android.os.PowerManager
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.integrations.adb.RecorderWriteAnswer
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import com.baba.callvault.integrations.adb.BoundedName

/**
 * CallVault on the battery allow-list, put there by the recorder (shell) when that is not against the user (BabApps #421).
 * With the exemption on, Android lets the app start its foreground service from a cached process.
 *
 * WHO TURNED IT OFF is the question, and Android does not say: `ACTION_POWER_SAVE_WHITELIST_CHANGED` is a protected system
 * broadcast without a caller, and the deviceidle list keeps no history. An app update does NOT reset the list (the platform
 * removes the entry only when the package is uninstalled). So the rule is the simplest one that never acts against the user:
 *  - the recorder applies it ONCE, when it was never on, the user did not decline it in setup, and this is a fresh install;
 *  - after that, any off is the user's (or an OEM manager's, which cannot be told apart): never applied again, and Home keeps
 *    showing its battery card;
 *  - an install that existed before this version (the store is new but the app was updated since it was installed) is
 *    unknown, so it is the user's: recorded, never applied.
 * Never during a call (checked here, again right before the write, and by the recorder). Every apply and every skip is
 * written to the always-on transport timeline with its reason.
 */
object BatteryAllowList {

    enum class Action { NONE, APPLY }

    /** What was seen and done. Each writer changes only its own fields (see [Store.update]). */
    data class State(
        val everOn: Boolean = false,
        val userOff: Boolean = false,
        val setupDeclined: Boolean = false,
        /** The recorder's write was accepted once. Never applied again after that. */
        val appliedOnce: Boolean = false,
        /** The user opened the system prompt (setup or Home card) and the answer has not been judged yet. */
        val pendingAsk: Boolean = false,
        val lastTryAt: Long = 0L,
        val tries: Int = 0,
    )

    /** Why a pass did or did not apply: each is a word of ours for the always-on line. */
    enum class Reason(val line: SystemLines) {
        UNREADABLE(SystemLines.BATT_R_UNREADABLE),
        ALREADY_ON(SystemLines.BATT_R_ALREADY_ON),
        USER_OFF(SystemLines.BATT_R_USER_OFF),
        EVER_ON(SystemLines.BATT_R_EVER_ON),
        DECLINED(SystemLines.BATT_R_DECLINED),
        PENDING_ASK(SystemLines.BATT_R_PENDING_ASK),
        APPLIED_ONCE(SystemLines.BATT_R_APPLIED_ONCE),
        SETUP_NOT_DONE(SystemLines.BATT_R_SETUP_NOT_DONE),
        CALL_UP(SystemLines.BATT_R_CALL_UP),
        NO_RECORDER(SystemLines.BATT_R_NO_RECORDER),
        GAVE_UP(SystemLines.BATT_R_GAVE_UP),
        WAITING(SystemLines.BATT_R_WAITING),
        APPLY(SystemLines.BATT_R_APPLY),
    }

    data class Decision(val action: Action, val reason: Reason) {
        /** The reason as a line (the give-up reason names the limit). */
        val reasonLine: SafeLine
            get() = if (reason == Reason.GAVE_UP) SafeLine.of(reason.line, Arg.count(MAX_TRIES)) else SafeLine.of(reason.line)
    }

    /** The recorder's answer, and whether it counts as an attempt (a held-back or busy one does not). */
    data class ApplyResult(val answer: RecorderWriteAnswer, val detail: SafeLine, val counts: Boolean = true)

    /** The phone, the recorder and the clock, replaceable so the real [runOnce] can be driven in a test. */
    interface Probes {
        fun exempt(): Boolean?
        /** True when the app was updated after it was installed: an install that predates this feature. */
        fun updatedSinceInstall(): Boolean
        fun setupDone(): Boolean
        fun callUp(): Boolean
        fun recorderUp(): Boolean
        fun apply(): ApplyResult
        fun now(): Long
    }

    /** A write that failed or went unanswered is not tried again for this long, and at most [MAX_TRIES] times in all. */
    const val RETRY_AFTER_TRY_MS = 24 * 60 * 60 * 1000L
    const val MAX_TRIES = 3

    private const val TAG = "CV:BatteryAllowList"
    private const val PREFS = "cv_battery_allowlist"
    private const val BINDER_CAP_MS = 15_000L
    private const val PASS_QUIET_MS = 30_000L
    private val lastLine = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val lastPassRequestAt = java.util.concurrent.atomic.AtomicLong(0L)

    fun decide(
        exempt: Boolean?, state: State, setupDone: Boolean, callUp: Boolean, recorderUp: Boolean, now: Long,
    ): Decision = when {
        exempt == null -> Decision(Action.NONE, Reason.UNREADABLE)
        exempt -> Decision(Action.NONE, Reason.ALREADY_ON)
        state.userOff -> Decision(Action.NONE, Reason.USER_OFF)
        state.everOn -> Decision(Action.NONE, Reason.EVER_ON)
        state.setupDeclined -> Decision(Action.NONE, Reason.DECLINED)
        state.pendingAsk -> Decision(Action.NONE, Reason.PENDING_ASK)
        state.appliedOnce -> Decision(Action.NONE, Reason.APPLIED_ONCE)
        !setupDone -> Decision(Action.NONE, Reason.SETUP_NOT_DONE)
        callUp -> Decision(Action.NONE, Reason.CALL_UP)
        !recorderUp -> Decision(Action.NONE, Reason.NO_RECORDER)
        state.tries >= MAX_TRIES -> Decision(Action.NONE, Reason.GAVE_UP)
        state.lastTryAt != 0L && now - state.lastTryAt < RETRY_AFTER_TRY_MS ->
            Decision(Action.NONE, Reason.WAITING)
        else -> Decision(Action.APPLY, Reason.APPLY)
    }

    /**
     * One pass on a worker thread: remember what the setting says, apply when [decide] allows, log why. 
     */
    fun runOnce(context: Context, probes: Probes = RealProbes(context)) {
        val store = Store(context)
        val exempt = probes.exempt()
        // First look on an install that predates this feature: unknown, so the user's.
        val legacy = !store.initialized() && probes.updatedSinceInstall()
        val seen = store.update { s ->
            when {
                exempt == true -> s.copy(everOn = true, userOff = false, pendingAsk = false)
                legacy -> s.copy(userOff = true)
                exempt == false && s.pendingAsk -> s.copy(setupDeclined = true, pendingAsk = false)
                exempt == false && (s.everOn || s.appliedOnce) -> s.copy(userOff = true)
                else -> s
            }
        }
        if (legacy) say(context, SafeLine.of(SystemLines.BATT_LEGACY, exemptArg(exempt)))
        val decision = decide(exempt, seen, probes.setupDone(), probes.callUp(), probes.recorderUp(), probes.now())
        if (decision.action == Action.NONE) {
            say(context, SafeLine.of(SystemLines.BATT_NOT_APPLIED, Arg.line(decision.reasonLine), exemptArg(exempt)))
            if (!probes.recorderUp()) lastPassRequestAt.set(0L) // nothing was learnt: the next trigger may run at once
            return
        }
        // The last look, right before the write: a call, and the user's answer that may have landed since the load.
        val exemptNow = probes.exempt()
        val setupDoneNow = probes.setupDone()
        val callNow = probes.callUp()
        val recorderNow = probes.recorderUp()
        val recheck = decide(exemptNow, store.load(), setupDoneNow, callNow, recorderNow, probes.now()) // the state is read LAST
        if (recheck.action != Action.APPLY) {
            say(context, SafeLine.of(SystemLines.BATT_NOT_APPLIED_RECHECK, Arg.line(recheck.reasonLine)))
            return
        }
        val result = probes.apply()
        val after = probes.exempt()
        val now = probes.now()
        store.update { s ->
            when {
                result.answer == RecorderWriteAnswer.OK ->
                    s.copy(appliedOnce = true, everOn = s.everOn || after == true, tries = 0, lastTryAt = 0L)
                result.counts -> s.copy(tries = s.tries + 1, lastTryAt = now)
                else -> s
            }
        }
        if (result.answer == RecorderWriteAnswer.OK) {
            say(context, SafeLine.of(SystemLines.BATT_APPLIED, Arg.line(decision.reasonLine), Arg.line(result.detail), exemptArg(after)))
        } else {
            say(context, SafeLine.of(SystemLines.BATT_NOT_APPLIED_ATTEMPT, Arg.line(result.detail), Arg.line(decision.reasonLine)))
        }
    }

    private const val WORK_NAME = "battery-allow-list"

    /**
     * Asks for one pass on a WorkManager thread (never the binder thread that delivers the recorder, never Main). Called on
     * every fresh recorder binder (never throttled: it is the one moment a recorder is there) and on app resume (at most one
     * request per 30 s, and a pass that found no recorder gives its window back, see [runOnce]); KEEP, so a burst is one pass.
     */
    fun requestPass(context: Context, now: Long = System.currentTimeMillis(), throttled: Boolean = true): Boolean {
        if (throttled) {
            val last = lastPassRequestAt.get()
            if (now - last < PASS_QUIET_MS || !lastPassRequestAt.compareAndSet(last, now)) return false
        }
        runCatching {
            // The connect pass (unthrottled) is appended after a resume pass that may have read "no recorder" just before the binder arrived.
            val policy = if (throttled) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, OneTimeWorkRequestBuilder<PassWorker>().build())
        }.onFailure { AppLogger.w(TAG, "Could not queue the battery allow-list pass: ${it.message}") }
        return true
    }

    /**
     * The user is about to answer the system prompt (a Home card tap). Call on an IO thread, BEFORE the screen opens: the
     * answer is judged at the next look (off then means declined), never by a pass that runs while the prompt is up.
     */
    fun markUserAsked(context: Context) {
        Store(context).update { if (RealProbes(context).exempt() == true) it else it.copy(pendingAsk = true) }
        say(context, SafeLine.of(SystemLines.BATT_PROMPT_OPENED))
    }

    class PassWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result {
            runCatching { runOnce(applicationContext) }
                .onFailure { say(applicationContext, SafeLine.of(SystemLines.BATT_PASS_FAILED, Arg.failure(it))) }
            return Result.success()
        }
    }

    /** The user's own answer in setup (the system prompt came back): on is remembered, off is a decline that is never overridden. */
    fun noteSetupResult(context: Context, exempt: Boolean? = RealProbes(context).exempt()) {
        Store(context).update { s ->
            when (exempt) {
                true -> s.copy(everOn = true, userOff = false, setupDeclined = false, pendingAsk = false)
                false -> s.copy(setupDeclined = true, pendingAsk = false)
                null -> s
            }
        }
        say(context, SafeLine.of(SystemLines.BATT_SETUP_ANSWER, exemptArg(exempt)))
    }

    fun load(context: Context): State = Store(context).load()

    internal fun forgetForTest() { lastLine.set(null); lastPassRequestAt.set(0L) }

    /** One line per distinct text, so a phone that reconnects often does not fill the timeline. */
    private fun say(context: Context, line: SafeLine) {
        val text = line.render()
        AppLogger.i(TAG, text)
        if (lastLine.getAndSet(text) != text) runCatching { TransportTimeline.event(context, line) }
    }

    /** `true`, `false`, or `?` when the setting could not be read. */
    private fun exemptArg(exempt: Boolean?): Arg = exempt?.let { Arg.flag(it) } ?: Arg.line(SafeLine.of(SystemLines.WORD_UNKNOWN))

    /** Every load-modify-save is one step under [LOCK]; written with commit(): callers are worker or IO threads. */
    private class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun initialized(): Boolean = prefs.getBoolean("initialized", false)

        fun load() = State(
            everOn = prefs.getBoolean("ever_on", false),
            userOff = prefs.getBoolean("user_off", false),
            setupDeclined = prefs.getBoolean("setup_declined", false),
            appliedOnce = prefs.getBoolean("applied_once", false),
            pendingAsk = prefs.getBoolean("pending_ask", false),
            lastTryAt = prefs.getLong("last_try_at", 0L),
            tries = prefs.getInt("tries", 0),
        )

        fun update(change: (State) -> State): State = synchronized(LOCK) {
            val next = change(load())
            prefs.edit()
                .putBoolean("initialized", true)
                .putBoolean("ever_on", next.everOn).putBoolean("user_off", next.userOff)
                .putBoolean("setup_declined", next.setupDeclined).putBoolean("applied_once", next.appliedOnce)
                .putBoolean("pending_ask", next.pendingAsk)
                .putLong("last_try_at", next.lastTryAt).putInt("tries", next.tries)
                .commit()
            next
        }
    }

    private val LOCK = Any()

    /** What the recorder answers to an accepted write (BatteryAllowListWrite): our own words and our own package. */
    private const val ADDED_ANSWER_PREFIX = "ok: Added: "

    /** The recorder's own answer (a shell's line is foreign text): control characters out, then a skeleton of its first 120 characters. */
    private fun recorderSaid(answer: String?, ourPackage: String): SafeLine =
        if (answer == ADDED_ANSWER_PREFIX + ourPackage) SafeLine.of(SystemLines.BATT_D_SAID_ADDED, Arg.pkg(ourPackage)) else SafeLine.of(SystemLines.BATT_D_SAID, Arg.skeleton(answer.orEmpty().replace(Regex("[\\p{Cntrl}]+"), " ").trim().take(120)))

    private class RealProbes(private val context: Context) : Probes {
        override fun exempt(): Boolean? = runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
        }.getOrNull()

        override fun updatedSinceInstall(): Boolean = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.lastUpdateTime != info.firstInstallTime
        }.getOrDefault(true) // unreadable: unknown, so the user's

        override fun setupDone(): Boolean = runCatching { AppPreferences(context).isPrivilegedTransportSetUp() }.getOrDefault(false)

        // Unreadable reads as "no call": the recorder refuses while it is recording, which is the second look.
        override fun callUp(): Boolean = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(false)

        override fun recorderUp(): Boolean = RecorderConnection.service?.asBinder()?.isBinderAlive == true

        override fun now(): Long = System.currentTimeMillis()

        override fun apply(): ApplyResult {
            val recorder = RecorderConnection.service?.takeIf { it.asBinder().isBinderAlive }
                ?: return ApplyResult(RecorderWriteAnswer.UNAVAILABLE, SafeLine.of(SystemLines.BATT_D_NO_RECORDER), counts = false)
            val outcome = BoundedCall.run(BoundedName.BATTERY_ALLOWLIST, BINDER_CAP_MS, { AppLogger.w(TAG, it.render()) }) { recorder.allowBatteryUse() }
            return when (outcome) {
                is BoundedResult.Done -> RecorderWriteAnswer.parse(outcome.value).let { ApplyResult(it, recorderSaid(outcome.value, context.packageName), counts = it != RecorderWriteAnswer.REFUSED_CALL) }
                is BoundedResult.Busy -> ApplyResult(RecorderWriteAnswer.UNAVAILABLE, SafeLine.of(SystemLines.BATT_D_BUSY), counts = false)
                // Neither counts as a try: an older recorder without the call answers null or throws (a missing method, an
                // unknown transaction), and that must never make CallVault give up for good.
                is BoundedResult.Threw -> ApplyResult(RecorderWriteAnswer.FAILED, SafeLine.of(SystemLines.BATT_D_THREW, Arg.cls(outcome.error)), counts = false)
                is BoundedResult.NoValue -> ApplyResult(RecorderWriteAnswer.UNAVAILABLE, SafeLine.of(SystemLines.BATT_D_NO_VALUE), counts = false)
                else -> ApplyResult(RecorderWriteAnswer.UNAVAILABLE, SafeLine.of(SystemLines.BATT_D_TIMED_OUT, Arg.ms(BINDER_CAP_MS), Arg.cls(outcome::class)))
            }
        }
    }
}
