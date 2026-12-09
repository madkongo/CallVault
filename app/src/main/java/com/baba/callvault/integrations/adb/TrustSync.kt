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
import com.baba.callvault.server.TrustAllowReply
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
        // M-6: the sync writes 1 for a few seconds; the same gate as every other 1 of ours (the user's off, the revert window).
        val gate = AdbShell.wifiEnableGate(context)
        if (gate != WirelessDebuggingEnable.WRITE) return SyncResult(SyncEnd.ENABLE_GATE, null)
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
        if (allowFirst) {
            // On the 3-argument API Android itself writes 1 at the allow: marked ours first, or the observer takes it for the user's (M-6).
            AdbShell.markOwnWirelessDebuggingWrite(1)
            TrustRecorderClient.allow(listOf(current))
        }
        val served = TrustRecorderClient.snapshot() ?: return SyncEnd.NO_ANSWER // no answer is unknown, never "not needed" (sf M5)
        if (served.served != true) return SyncEnd.SYNC_NOT_NEEDED
        if (!ownWrite(context, 1)) return SyncEnd.ONE_REFUSED // nothing changed: the switch is still 0
        upThenSettle(context)
        if (!ownWrite(context, 0)) return SyncEnd.WRITE_FAILED
        return if (waitFor(DOWN_WAIT_MS) { TrustRecorderClient.disableProven()?.first == true }) SyncEnd.SYNCED_OFF else SyncEnd.HIDDEN_SERVER
    }

    /** The 1-then-0 pair for a recovery (the marker is the caller's): true when the server was proven stopped. */
    fun pairForRecovery(context: Context): Boolean {
        if (!ownWrite(context, 1)) return false
        upThenSettle(context)
        return ownWrite(context, 0) && waitFor(DOWN_WAIT_MS) { TrustRecorderClient.disableProven()?.first == true }
    }

    /** Android's server must be up before the 0, or DISABLE meets a server that is not running yet; not seen up is said (sf M6). */
    private fun upThenSettle(context: Context) {
        if (!waitFor(UP_WAIT_MS) { TrustRecorderClient.disableProven()?.first == false }) {
            timeline(context, SafeLine.of(TrustLines.TW_SYNC_UP_NOT_SEEN, Arg.ms(UP_WAIT_MS)))
        }
        SystemClock.sleep(SETTLE_MS)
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

    /**
     * [stale]: the marker is older than the 143 bound; [userOff]: a change of the user's was seen since. A sync (restoreTo 0)
     * is finished even when stale (M-3): a 0 never prompts, and leaving a 1 of ours on would leave the user's off switch on.
     */
    fun before(context: Context, marker: JoinToggleMarker, raw: Int?, stale: Boolean, userOff: Boolean): Step? {
        if (marker.restoreTo() == 0) return if (userOff) null else syncRecovery(context, marker, raw)
        if (stale || userOff) return null
        val key = marker.trustKey() ?: return null
        if (raw != 0) return null // already on (or unreadable, handled before): the restore writes nothing
        val entry = WifiTrustWire.entryOf(key)
        val id = TrustRecorderClient.identity()
        if (id == null) {
            if (waitGoesOn(context, marker)) return Step(null)
            return null
        }
        val same = entry != null && id.current?.bssid == entry.bssid
        val verified = if (same && entry != null) allowAsOurs(entry) else null
        TrustSync.timeline(context, SafeLine.of(TrustLines.TW_RECOVERY_TRUST, Arg.code(if (!same) Tri.NO else Tri.of(verified))))
        return null
    }

    /**
     * Review R2-M3: the allow here runs with the switch at 0, and on the 3-argument API Android writes the 1 itself. It is marked
     * ours first, as at R5/R5r/R8 (M-6), or the observer takes it for the user's and later releases leave Wireless debugging on.
     */
    internal fun allowAsOurs(
        entry: TrustEntry,
        mark: (Int) -> Unit = AdbShell::markOwnWirelessDebuggingWrite,
        allow: (List<TrustEntry>) -> TrustAllowReply? = TrustRecorderClient::allow,
    ): Boolean? {
        mark(1)
        return allow(listOf(entry))?.verified?.firstOrNull()
    }

    /**
     * The 60 s wait for a silent recorder (M-2): elapsed time stamped with the boot count, so a reboot ends it at once (an
     * elapsed stamp of another boot means nothing) and a wall-clock change cannot stretch it. True while it goes on (the marker renewed); false once it is over, said with RECOVERY_PROMPT. A wait
     * that cannot be stored ends at once (sf M4): a wait that never ends would leave the switch off for good.
     */
    internal fun waitGoesOn(context: Context, marker: JoinToggleMarker): Boolean {
        val boot = FirstUnlock.bootCount(context)
        val now = SystemClock.elapsedRealtime()
        val w = marker.recoveryWait()
        val over: TrustSkip? = when {
            w == null -> if (marker.noteRecoveryWait(now, boot)) {
                TrustSync.timeline(context, SafeLine.of(TrustLines.TW_RECOVERY_WAIT, Arg.ms(RECOVERY_WAIT_MS)))
                null
            } else TrustSkip.WAIT_UNRECORDED
            w.second != boot -> TrustSkip.NEW_BOOT
            now - w.first !in 0 until RECOVERY_WAIT_MS -> TrustSkip.NO_ANSWER
            else -> null
        }
        if (over == null) { marker.renew(); return true }
        TrustSync.timeline(context, SafeLine.of(TrustLines.TW_RECOVERY_PROMPT, Arg.code(over)))
        return false
    }

    /**
     * restoreTo 0: write 0 when it reads 1 (only while USB debugging keeps adbd up, CRITICAL-1), then the pair when Android still
     * serves it. The marker is cleared only once the pair is proven or nothing is served (sf H2, M-3): otherwise it is kept and the
     * next tick tries again, with one always-on line.
     */
    private fun syncRecovery(context: Context, marker: JoinToggleMarker, raw: Int?): Step? {
        if (raw == null) return null
        if (raw == 1) {
            val guard = guardForZero(context)
            if (guard != true) {
                marker.renew()
                val first = !marker.zeroFailSaid()
                if (first) marker.noteZeroFailSaid()
                return Step(if (first) SafeLine.of(TrustLines.TW_RECOVERY_SYNC_WAITS, Arg.code(if (guard == null) TrustSkip.NO_ANSWER else TrustSkip.GUARD)) else null)
            }
            if (!TrustSync.ownWrite(context, 0)) { marker.renew(); return Step(null) } // ownWrite said why; the next tick tries again
        }
        val wrote = raw == 1
        val snap = TrustRecorderClient.snapshot()
        if (snap == null) {
            // Unknown: the server may still run. Waited like the trust recovery, then let go with the switch at 0 (ours, as before).
            if (waitGoesOn(context, marker)) return Step(null)
        }
        val served = snap?.served
        var pair: Tri = Tri.NO
        if (served == true) {
            val ok = guardForZero(context) == true && TrustSync.pairForRecovery(context)
            pair = Tri.of(ok)
            if (!ok) {
                marker.renew()
                TrustSync.timeline(context, SafeLine.of(TrustLines.TW_RECOVERY_SYNC_KEPT))
                return Step(SafeLine.of(TrustLines.TW_RECOVERY_SYNC, Arg.flag(wrote), Arg.code(Tri.YES), Arg.code(pair)))
            }
        }
        TrustSync.finish(AppPreferences(context), marker)
        return Step(SafeLine.of(TrustLines.TW_RECOVERY_SYNC, Arg.flag(wrote), Arg.code(Tri.of(served)), Arg.code(pair)))
    }

    /** True only while a 0 cannot stop adbd: USB debugging on and adbd running (the listener is not needed for a 0 alone). */
    private fun guardForZero(context: Context): Boolean? {
        val g = TrustRecorderClient.guard()
        if (g != null && g.first != null) return g.first == true || g.second == "NOT_LOOPBACK"
        // The recorder is silent: the app's own reading of USB debugging, where it can tell; otherwise unknown.
        return if (runCatching { AdbShell.usbDebuggingState(context).isOn }.getOrDefault(false)) true else null
    }
}
