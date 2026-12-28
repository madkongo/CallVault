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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import kotlin.math.abs

/**
 * BabApps #681: does USB debugging hold adbd up on this phone? Learned from what the phone does, never from its make.
 *
 * Wireless debugging went off, and within [WINDOW_MS] the recorder died with adbd stopped while USB debugging reads on and
 * off-Wi-Fi recording is on: then USB debugging is not keeping adbd running here, so off-Wi-Fi recording stops at every
 * Wi-Fi drop. The readiness notice and the Home card then name the setting that fixes it ([showsAdvice]).
 *
 * In memory only (design 681 r1 D2): the pattern forms again at the next drop, which is when the words matter. It only reads
 * and logs: it writes no setting, and no launch or recovery path reads it.
 */
object UsbHoldsAdbdProbe {

    /** Measured gaps were about 200 ms (report 51); the margin covers a slow binder-death delivery (design D5). */
    const val WINDOW_MS = 1_500L
    private const val NONE = -1L

    enum class Verdict { UNKNOWN, NOT_HOLDING }

    /** What a judgement reads. [chargeOnlyAdb] is `allow_charging_adb`, null where the phone has no such setting. */
    data class Facts(
        val offlineOn: Boolean,
        val usb: UsbDebuggingState,
        val adbd: AdbdState,
        val chargeOnlyAdb: Int?,
        val wifi: WifiState,
    )

    /** The world's reads; tests replace them. */
    internal var read: (Context) -> Facts = ::readNow
    internal var log: (Context, SafeLine) -> Unit = { c, l -> runCatching { TransportTimeline.event(c, l) } }

    private val lock = Any()
    private var wdOffAtMs = NONE
    private var diedAtMs = NONE

    @Volatile
    var verdict: Verdict = Verdict.UNKNOWN
        private set

    /** Only a proven USB-debugging ON and a proven adbd STOPPED count (design D4). */
    internal fun matches(wdOffAt: Long, diedAt: Long, f: Facts): Boolean =
        wdOffAt >= 0 && diedAt >= 0 && abs(diedAt - wdOffAt) <= WINDOW_MS &&
            f.offlineOn && f.usb.isOn && f.adbd == AdbdState.STOPPED

    /** The Wireless-debugging switch was observed changing to off ([atMs]: elapsedRealtime). */
    fun onWdOff(context: Context, atMs: Long) = feed(context) { wdOffAtMs = atMs }

    /** A recorder binder death in the built-in mode ([atMs]: elapsedRealtime). Either order matches (design D3). */
    fun onRecorderDied(context: Context, atMs: Long) = feed(context) { diedAtMs = atMs }

    private fun feed(context: Context, store: () -> Unit) {
        synchronized(lock) {
            store()
            if (wdOffAtMs == NONE || diedAtMs == NONE || abs(diedAtMs - wdOffAtMs) > WINDOW_MS) return
            val facts = readOrLog(context) ?: return
            if (!matches(wdOffAtMs, diedAtMs, facts)) return
            val gap = abs(diedAtMs - wdOffAtMs)
            wdOffAtMs = NONE
            diedAtMs = NONE // one pair, one verdict line
            verdict = Verdict.NOT_HOLDING
            log(context, SafeLine.of(AdbLines.UH_NOT_HOLDING, Arg.ms(gap), Arg.line(chargeOnlyLine(facts.chargeOnlyAdb)), Arg.code(facts.wifi)))
        }
    }

    /**
     * A keep-alive tick with the recorder alive. Off Wi-Fi there is no Wireless debugging, so adbd running there proves
     * something else holds it up (the fix is on, or a cable in data mode): the verdict clears. Reads nothing while unset.
     */
    fun onAliveTick(context: Context) {
        if (verdict != Verdict.NOT_HOLDING) return
        synchronized(lock) {
            val facts = readOrLog(context) ?: return
            if (facts.adbd != AdbdState.RUNNING || facts.wifi != WifiState.NOT_CONNECTED) return
            verdict = Verdict.UNKNOWN
            log(context, SafeLine.of(AdbLines.UH_CLEARED, Arg.line(chargeOnlyLine(facts.chargeOnlyAdb))))
        }
    }

    /** True while the advice is right: the pattern was seen, off-Wi-Fi recording is on, and the charge-only option does not read on (D6). */
    fun showsAdvice(context: Context): Boolean {
        if (verdict != Verdict.NOT_HOLDING) return false
        val facts = readOrLog(context) ?: return false
        return facts.offlineOn && facts.chargeOnlyAdb != 1
    }

    /** A failed read makes no claim (no verdict, no advice) and is said once per process, not at every notice rebuild. */
    private fun readOrLog(context: Context): Facts? = runCatching { read(context) }
        .onFailure { if (!unreadableSaid) { unreadableSaid = true; log(context, SafeLine.of(AdbLines.UH_UNREADABLE, Arg.cls(it))) } }
        .getOrNull()

    @Volatile
    private var unreadableSaid = false

    /** `allow_charging_adb` as a typed line: its value as a capped status, or "absent" where the phone has no such setting. */
    private fun chargeOnlyLine(v: Int?): SafeLine = if (v == null) SafeLine.of(AdbLines.WORD_ABSENT) else SafeLine.of(AdbLines.UH_VALUE, Arg.status(v))

    private fun readNow(context: Context): Facts = Facts(
        offlineOn = AppPreferences(context).isOfflineRecordingEnabled(),
        usb = AdbShell.usbDebuggingState(context),
        adbd = AdbShell.adbdState(),
        chargeOnlyAdb = UsbOffSnapshot.chargingAdb(context),
        wifi = WifiState.of(context),
    )

    internal fun resetForTest() {
        synchronized(lock) {
            wdOffAtMs = NONE
            diedAtMs = NONE
            verdict = Verdict.UNKNOWN
        }
        unreadableSaid = false
        read = ::readNow
        log = { c, l -> runCatching { TransportTimeline.event(c, l) } }
    }
}
