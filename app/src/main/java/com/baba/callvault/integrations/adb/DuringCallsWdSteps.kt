/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.safelog.SafeLine

/**
 * Everything the "only during calls" worker reads or does (BabApps #124): the switch, the ledger, the call state, the network, the trust
 * store, the writes. The worker steps in [DuringCallsWd] only decide from these, so a test brings its own and proves the decisions that
 * keep the owner's rules ("only undo switches we set", "never turn off what the user turned on") without touching a phone's switches.
 * Every read here answers "unknown" instead of throwing.
 */
internal interface WorkSteps {
    fun modeActive(): Boolean
    /** True up, false idle, null unreadable. */
    fun callUp(): Boolean?
    /** True recording, false not (no recorder too), null the recorder could not say. */
    fun recorderRecording(): Boolean?
    fun wifi(): WifiState
    fun networkHash(): String?
    fun trust(hash: String?): DuringCallsWdPolicy.Trust
    fun refusedReprobeDue(hash: String?, nowWall: Long, afterReturn: Boolean): Boolean
    fun wdNow(): WdState
    fun wish(): UserWdWish
    fun autoBlocked(): Boolean
    fun writeState(): AppWriteState

    /** The ledger says the current on is ours and the user has not said they want it on. */
    fun ledgerMayReleaseOwnOn(): Boolean

    /** The probe's own switch-on; true only when the setting was really written. */
    fun enableWd(): Boolean

    /** The release (its own owner check and call veto decide whether it switches anything off). */
    fun release(reason: String)
    fun markTrusted(hash: String)
    fun markRefused(hash: String, nowWall: Long)
    fun tellRefused()

    fun say(key: String, line: SafeLine)

    /** A leftover pairing-refresh listener is closed on every worker pass (BabApps #496, C+); opens nothing. */
    suspend fun pairingClosePass() {}

    /** T1: the pairing refresh after a call, before our own Wireless debugging is released. */
    suspend fun pairingRefreshBeforeRelease() {}

    /** T2: the wake-up alarm's refresh. */
    suspend fun pairingAlarmRefresh() {}

    /** Plans the next alarm from what is known without a connection. */
    fun pairingPlan() {}
}

/** The phone's own [WorkSteps]. */
internal class DuringCallsWdSteps(private val context: Context) : WorkSteps {
    private val store = DuringCallsTrustStore(context)

    override fun modeActive() = DuringCallsWd.isActive(context)
    override fun callUp(): Boolean? = DuringCallsWd.callUpNow(context)
    override fun recorderRecording(): Boolean? = DuringCallsWd.recorderRecording()
    override fun wifi(): WifiState = WifiState.of(context)
    override fun networkHash(): String? = DuringCallsTrustStore.hashOfCurrent(context)
    override fun trust(hash: String?) = store.trustOf(hash)
    override fun refusedReprobeDue(hash: String?, nowWall: Long, afterReturn: Boolean) =
        store.refusedReprobeDue(hash, nowWall, DuringCallsWdPolicy.reprobeAgeMs(afterReturn))
    override fun wdNow(): WdState = runCatching { WirelessDebuggingReading.state(context) }.getOrDefault(WdState.UNKNOWN)
    override fun wish(): UserWdWish = runCatching { WdLedger.of(context).wish }.getOrDefault(UserWdWish.ASKING)
    override fun autoBlocked(): Boolean = AutoBlocker.cachedVerdict().blocking
    override fun writeState(): AppWriteState = AdbSettingsWriter.appWriteState(context)
    override fun ledgerMayReleaseOwnOn(): Boolean = runCatching { WdLedger.of(context).mayReleaseOwnOn }.getOrDefault(false)
    override fun enableWd(): Boolean = AdbShell.enableWirelessDebugging(context)
    override fun release(reason: String) = AdbShell.releaseWirelessDebugging(context, reason, endOfCallInDuringCallsMode = true)
    override fun markTrusted(hash: String) = store.markTrusted(hash)
    override fun markRefused(hash: String, nowWall: Long) = store.markRefused(hash, nowWall)
    override fun tellRefused() = DuringCallsWd.tellNetworkRefused(context)
    override fun say(key: String, line: SafeLine) = DuringCallsWd.say(context, key, line)
    override suspend fun pairingClosePass() = PairingRefreshRunner.closeOnly(context)
    override suspend fun pairingRefreshBeforeRelease() = PairingRefreshRunner.run(context, PairingRefreshPolicy.Trigger.CALL_END)
    override suspend fun pairingAlarmRefresh() = PairingRefreshRunner.run(context, PairingRefreshPolicy.Trigger.ALARM)
    override fun pairingPlan() = PairingRefreshRunner.plan(context)
}
