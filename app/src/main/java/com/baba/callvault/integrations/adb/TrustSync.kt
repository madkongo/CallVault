/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.WifiTrustWire
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.TrustLines

/**
 * BabApps #554 R5r: on a phone that keeps Wireless debugging served with the switch at 0 (Android 17's reconnect behaviour,
 * the Motorola quirk), the network is approved, then the app writes 1 and, once Android's server is up, 0, so AdbService's own
 * field follows and its DISABLE stops the server. Marked first (restoreTo 0, the trust key), under the revive lock, with every
 * write recorded as ours; a crash anywhere is finished by [JoinTrustRecovery] (write 0, and the pair again when still served).
 */
internal object TrustSync {
    const val UP_WAIT_MS = 3_000L
    const val SETTLE_MS = 300L
    const val STEP_MS = 100L
    val DOWN_WAIT_MS = AdbShell.JOIN_TOGGLE_OFF_MS + 700L

    fun run(context: Context, current: TrustEntry, allowFirst: Boolean, callUp: () -> Boolean): SyncResult {
        if (AutoBlocker.isBlocking(context)) return SyncResult(SyncEnd.AUTO_BLOCKER, null)
        val prefs = AppPreferences(context)
        val marker = JoinToggleMarker(context)
        return AdbShell.withReviveLockIfFree {
            if (callUp()) return@withReviveLockIfFree SyncResult(SyncEnd.VETOED, null)
            if (!marker.begin(prefs.wasWirelessDebuggingEnabledByUs(), trustKey = WifiTrustWire.entry(current), restoreTo = 0)) {
                timeline(context, SafeLine.of(AdbLines.JT_MARKER_FAIL))
                return@withReviveLockIfFree SyncResult(SyncEnd.WRITE_FAILED, null)
            }
            val end = pair(context, current, allowFirst)
            // Back at 0 (or never moved): ownership as before, marker cleared. A failed 0 keeps the marker for the recovery.
            if (end != SyncEnd.WRITE_FAILED) finish(prefs, marker)
            SyncResult(end, TrustRecorderClient.snapshot()?.trusted)
        } ?: SyncResult(SyncEnd.BUSY, null)
    }

    private fun pair(context: Context, current: TrustEntry, allowFirst: Boolean): SyncEnd {
        if (allowFirst) TrustRecorderClient.allow(listOf(current))
        if (TrustRecorderClient.snapshot()?.served != true) return SyncEnd.SYNC_NOT_NEEDED
        if (!ownWrite(context, 1)) return SyncEnd.ONE_REFUSED // nothing changed: the switch is still 0
        // Android's server must be up before the 0, or DISABLE meets a server that is not running yet.
        waitFor(UP_WAIT_MS) { TrustRecorderClient.disableProven()?.first == false }
        SystemClock.sleep(SETTLE_MS)
        if (!ownWrite(context, 0)) return SyncEnd.WRITE_FAILED
        return if (waitFor(DOWN_WAIT_MS) { TrustRecorderClient.disableProven()?.first == true }) SyncEnd.SYNCED_OFF else SyncEnd.HIDDEN_SERVER
    }

    /** The 1-then-0 pair for a recovery (the marker is the caller's): true when the server was proven stopped. */
    fun pairForRecovery(context: Context): Boolean {
        if (!ownWrite(context, 1)) return false
        waitFor(UP_WAIT_MS) { TrustRecorderClient.disableProven()?.first == false }
        SystemClock.sleep(SETTLE_MS)
        return ownWrite(context, 0) && waitFor(DOWN_WAIT_MS) { TrustRecorderClient.disableProven()?.first == true }
    }

    fun finish(prefs: AppPreferences, marker: JoinToggleMarker) {
        prefs.setWirelessDebuggingEnabledByUs(marker.priorEnabledByUs())
        marker.clear()
    }

    /** The app's own write, marked as ours before it is made (the switch observer must not take it for the user's). */
    fun ownWrite(context: Context, value: Int): Boolean {
        // Auto Blocker can strike between the run's gate and this write (N2-113): no write while it blocks, and say so.
        if (AutoBlocker.isBlocking(context)) {
            timeline(context, SafeLine.of(TrustLines.TW_SYNC, Arg.code(SyncEnd.AUTO_BLOCKER), Arg.count(value)))
            return false
        }
        AdbShell.markOwnWirelessDebuggingWritePending(value)
        val r = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, value.toString(), WritePlan.APP_ONLY)
        if (r.written) AdbShell.confirmOwnWirelessDebuggingWrite(value) else AdbShell.unmarkOwnWirelessDebuggingWrite(value)
        if (!r.written && !r.alreadySet) timeline(context, SafeLine.of(TrustLines.TW_SYNC, Arg.code(SyncEnd.WRITE_FAILED), Arg.count(value)))
        return r.written || r.alreadySet
    }

    private fun waitFor(budgetMs: Long, done: () -> Boolean): Boolean {
        var waited = 0L
        while (waited <= budgetMs) {
            if (done()) return true
            SystemClock.sleep(STEP_MS)
            waited += STEP_MS
        }
        return false
    }

    fun timeline(context: Context, line: SafeLine) {
        SetupLog.i(SetupTag.ADB_SHELL, line)
        runCatching { TransportTimeline.event(context, line) }
    }
}

/**
 * BabApps #554 §4 crash table: what a recovery does first when the cut-short toggle carried a trust key or was a sync.
 * Returns a step to end the recovery with (the marker handled here), or null to let the ordinary 143 recovery go on.
 */
internal object JoinTrustRecovery {
    /** How long a recovery waits (tick by tick, never blocking) for the recorder before writing the 1 without the trust. */
    const val RECOVERY_WAIT_MS = 60_000L

    class Step(val line: SafeLine?, val wroteOn: Boolean = false)

    fun before(context: Context, marker: JoinToggleMarker, raw: Int?, leaveAlone: Boolean): Step? {
        if (leaveAlone) return null
        if (marker.restoreTo() == 0) return syncRecovery(context, marker, raw)
        val key = marker.trustKey() ?: return null
        if (raw != 0) return null // already on (or unreadable, handled before): the restore writes nothing
        val entry = WifiTrustWire.entryOf(key)
        val id = TrustRecorderClient.identity()
        if (id == null) {
            val now = SystemClock.elapsedRealtime()
            val since = marker.recoveryWaitSince() ?: now.also { marker.noteRecoveryWait(it) }
            if (now - since < RECOVERY_WAIT_MS) {
                marker.renew()
                return Step(if (since == now) SafeLine.of(TrustLines.TW_RECOVERY_WAIT, Arg.ms(RECOVERY_WAIT_MS)) else null)
            }
            TrustSync.timeline(context, SafeLine.of(TrustLines.TW_RECOVERY_PROMPT, Arg.code(TrustSkip.NO_ANSWER)))
            return null
        }
        val same = entry != null && id.current?.bssid == entry.bssid
        val verified = if (same && entry != null) TrustRecorderClient.allow(listOf(entry))?.verified?.firstOrNull() else null
        TrustSync.timeline(context, SafeLine.of(TrustLines.TW_RECOVERY_TRUST, Arg.code(if (!same) Tri.NO else Tri.of(verified))))
        return null
    }

    /** restoreTo 0: write 0 when it reads 1, then the pair when Android still serves it; ownership as before, marker cleared. */
    private fun syncRecovery(context: Context, marker: JoinToggleMarker, raw: Int?): Step? {
        if (raw == null) return null
        val wrote = raw == 1 && TrustSync.ownWrite(context, 0)
        if (raw == 1 && !wrote) return Step(null) // kept: the next tick tries again
        val served = TrustRecorderClient.snapshot()?.served
        if (served == true) TrustSync.pairForRecovery(context)
        TrustSync.finish(AppPreferences(context), marker)
        return Step(SafeLine.of(TrustLines.TW_RECOVERY_SYNC, Arg.flag(wrote), Arg.code(Tri.of(served))))
    }
}
