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

/**
 * CallVault on the battery allow-list, put there by the recorder (shell) when that is not against the user (BabApps #421).
 * With the exemption on, Android lets the app start its foreground service from a cached process.
 *
 * WHO TURNED IT OFF is the whole question, and Android does not say: `ACTION_POWER_SAVE_WHITELIST_CHANGED` is a protected
 * system broadcast that carries no caller, and the deviceidle list keeps no history. So CallVault infers, and any doubt
 * means "the user":
 *  - it is applied when it was never on and the user did not decline it in setup (a fresh install);
 *  - it is applied again only with positive evidence it was not the user: the app's own update time moved since it was
 *    last seen on (an update or reinstall resets the list);
 *  - an off seen with no update since it was on is the user's, remembered, and left off for good (Home keeps showing the
 *    existing battery card). An OEM battery manager's reset cannot be told apart from the user's, so it counts as the user's.
 * Never during a call (checked here and again by the recorder). Every apply and every skip is written to the always-on
 * transport timeline with its reason.
 */
object BatteryAllowList {

    enum class Action { NONE, APPLY }

    /** What was seen. [onUpdateTime] is the app's lastUpdateTime when it last read ON. */
    data class State(
        val everOn: Boolean = false,
        val onUpdateTime: Long = 0L,
        val userOff: Boolean = false,
        val setupDeclined: Boolean = false,
        val lastApplyAt: Long = 0L,
    )

    data class Decision(val action: Action, val reason: String)

    /** The phone, the recorder and the clock, replaceable so the real [runOnce] can be driven in a test. */
    interface Probes {
        fun exempt(): Boolean?
        fun updateTime(): Long
        fun setupDone(): Boolean
        fun callUp(): Boolean
        fun recorderUp(): Boolean
        fun apply(): RecorderWriteAnswer
        fun now(): Long
    }

    /** A write the phone accepted but did not keep (an OEM that ignores the list) is not tried again for this long. */
    const val RETRY_AFTER_APPLY_MS = 24 * 60 * 60 * 1000L

    private const val TAG = "CV:BatteryAllowList"
    private const val PREFS = "cv_battery_allowlist"
    private const val BINDER_CAP_MS = 15_000L
    private val lastLine = java.util.concurrent.atomic.AtomicReference<String?>(null)

    fun decide(
        exempt: Boolean?, state: State, updateTime: Long, setupDone: Boolean, callUp: Boolean, recorderUp: Boolean, now: Long,
    ): Decision = when {
        exempt == null -> Decision(Action.NONE, "the setting cannot be read")
        exempt -> Decision(Action.NONE, "already on")
        state.userOff -> Decision(Action.NONE, "the user turned it off; left off")
        state.setupDeclined -> Decision(Action.NONE, "the user declined it in setup; left off")
        !setupDone -> Decision(Action.NONE, "setup is not finished")
        callUp -> Decision(Action.NONE, "a call is in progress")
        !recorderUp -> Decision(Action.NONE, "no recorder is connected")
        state.lastApplyAt != 0L && now - state.lastApplyAt < RETRY_AFTER_APPLY_MS ->
            Decision(Action.NONE, "applied earlier and the phone does not keep it; not repeated within a day")
        !state.everOn -> Decision(Action.APPLY, "setup: it was never on and the user did not decline it")
        updateTime != state.onUpdateTime -> Decision(Action.APPLY, "reset since the app was updated or reinstalled")
        else -> Decision(Action.NONE, "off with no sign it was not the user: treated as the user's; left off")
    }

    /** One pass on a worker thread: look at the setting, remember what it says, apply when [decide] allows, log why. */
    fun runOnce(context: Context, probes: Probes = RealProbes(context)) {
        val store = Store(context)
        val exempt = probes.exempt()
        val update = probes.updateTime()
        val now = probes.now()
        var state = store.load()
        // What the setting says now, remembered.
        if (exempt == true && !(state.everOn && state.onUpdateTime == update && !state.userOff && !state.setupDeclined)) {
            state = state.copy(everOn = true, onUpdateTime = update, userOff = false, setupDeclined = false)
            store.save(state)
        } else if (exempt == false && state.everOn && !state.userOff && state.onUpdateTime == update) {
            // On when last seen, and the app has not been updated since: nothing but the user (or an OEM we cannot tell apart) turned it off.
            state = state.copy(userOff = true)
            store.save(state)
        }
        val decision = decide(exempt, state, update, probes.setupDone(), probes.callUp(), probes.recorderUp(), now)
        if (decision.action == Action.NONE) {
            say(context, "battery allow-list: not applied (${decision.reason}) exempt=${exempt ?: "?"}")
            return
        }
        // The last look, right before the write.
        if (probes.callUp()) {
            say(context, "battery allow-list: not applied (a call started just before the write) exempt=false")
            return
        }
        val answer = probes.apply()
        val after = probes.exempt()
        // Only an answered write counts (a refused or failed one may be tried at the next connect); one that stuck clears the
        // back-off, one the phone did not keep starts it.
        if (answer == RecorderWriteAnswer.OK) {
            state = state.copy(lastApplyAt = if (after == true) 0L else now, everOn = if (after == true) true else state.everOn, onUpdateTime = if (after == true) update else state.onUpdateTime)
            store.save(state)
        }
        say(context, "battery allow-list: applied by the recorder (${decision.reason}); recorder answered $answer; reads exempt=${after ?: "?"}")
    }

    private const val WORK_NAME = "battery-allow-list"

    /**
     * Asks for one pass on a WorkManager thread (never the binder thread that delivers the recorder, never Main). Called on
     * every fresh recorder binder; KEEP, so a burst of reconnects is one pass.
     */
    fun requestPass(context: Context) {
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<PassWorker>().build(),
            )
        }.onFailure { AppLogger.w(TAG, "Could not queue the battery allow-list pass: ${it.message}") }
    }

    class PassWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result {
            runCatching { runOnce(applicationContext) }
                .onFailure { say(applicationContext, "battery allow-list: pass failed: ${it.javaClass.simpleName}: ${it.message}") }
            return Result.success()
        }
    }

    /** The user's own answer in setup (the system prompt came back): on is remembered, off is a decline that is never overridden. */
    fun noteSetupResult(context: Context, exempt: Boolean? = RealProbes(context).exempt(), updateTime: Long = RealProbes(context).updateTime()) {
        val store = Store(context)
        val state = store.load()
        when (exempt) {
            true -> store.save(state.copy(everOn = true, onUpdateTime = updateTime, userOff = false, setupDeclined = false))
            false -> store.save(state.copy(setupDeclined = true))
            null -> Unit
        }
        say(context, "battery allow-list: the user's answer in setup: exempt=${exempt ?: "?"}")
    }

    fun load(context: Context): State = Store(context).load()

    internal fun forgetForTest() = lastLine.set(null)

    /** One line per distinct text, so a phone that reconnects often does not fill the timeline. */
    private fun say(context: Context, line: String) {
        AppLogger.i(TAG, line)
        if (lastLine.getAndSet(line) != line) runCatching { TransportTimeline.event(context, line) }
    }

    /** Written with commit(): the caller is a worker thread, and a kill must not lose "the user said no". */
    private class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun load() = State(
            everOn = prefs.getBoolean("ever_on", false),
            onUpdateTime = prefs.getLong("on_update_time", 0L),
            userOff = prefs.getBoolean("user_off", false),
            setupDeclined = prefs.getBoolean("setup_declined", false),
            lastApplyAt = prefs.getLong("last_apply_at", 0L),
        )

        fun save(s: State) {
            prefs.edit()
                .putBoolean("ever_on", s.everOn).putLong("on_update_time", s.onUpdateTime)
                .putBoolean("user_off", s.userOff).putBoolean("setup_declined", s.setupDeclined)
                .putLong("last_apply_at", s.lastApplyAt)
                .commit()
        }
    }

    private class RealProbes(private val context: Context) : Probes {
        override fun exempt(): Boolean? = runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
        }.getOrNull()

        override fun updateTime(): Long = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)

        override fun setupDone(): Boolean = runCatching { AppPreferences(context).isPrivilegedTransportSetUp() }.getOrDefault(false)

        // Unreadable reads as "no call": the recorder refuses while it is recording, which is the second look.
        override fun callUp(): Boolean = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(false)

        override fun recorderUp(): Boolean = RecorderConnection.service?.asBinder()?.isBinderAlive == true

        override fun now(): Long = System.currentTimeMillis()

        override fun apply(): RecorderWriteAnswer {
            val recorder = RecorderConnection.service?.takeIf { it.asBinder().isBinderAlive } ?: return RecorderWriteAnswer.UNAVAILABLE
            val outcome = BoundedCall.run("cv-battery-allowlist", BINDER_CAP_MS, { AppLogger.w(TAG, it) }) { recorder.allowBatteryUse() }
            return RecorderWriteAnswer.parse((outcome as? BoundedResult.Done)?.value)
        }
    }
}
