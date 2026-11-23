/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** Events after which adbd is looked at at once instead of at the next keep-alive tick (audit #4). */
enum class AdbdEarlyCheckTrigger(val label: String) {
    SCREEN_ON("screen on"),
    WIFI_JOINED("Wi-Fi joined"),
    USB_STATE_CHANGED("USB state changed"),
    RECORDER_DIED("recorder died"),
}

/**
 * Event-driven early looks at adbd (audit #4, a17transport). A stopped adbd with both switches reading on can stay stopped
 * for hours (GH #89); recovery used to wait for the minute tick to accumulate two sightings, so a call starting meanwhile
 * was lost. Each event below asks for a look now, and a first stopped sighting is confirmed [CONFIRM_DELAY_MS] later so the
 * revival can act within seconds, not minutes. The back-off, the call veto and the connected-recorder veto in the revival
 * itself still decide whether a cycle may run; nothing here cycles anything.
 */
object AdbdEarlyCheckPolicy {
    /** Longer than [AdbdRevivalPolicy.STUCK_AFTER_MS] so the confirming look sees a stop that is already "stuck". */
    const val CONFIRM_DELAY_MS = 11_000L

    /** Events closer together than this are one check (a screen-on, a USB state change and a Wi-Fi join often arrive together). */
    const val MIN_GAP_MS = 15_000L

    fun shouldRun(usesAdb: Boolean, recordingSwitchedOff: Boolean, recorderAlive: Boolean): Boolean =
        usesAdb && !recordingSwitchedOff && !recorderAlive

    /** After the first look: another one is worth scheduling only while adbd reads stopped and has not yet been seen twice. */
    fun needsConfirmingLook(state: AdbdState, streak: AdbdStoppedStreak): Boolean =
        state == AdbdState.STOPPED && streak.checks < 2

    /** Item 1: switching Wireless debugging ON is never part of an early check while a refusal stands on this network. */
    fun mayEnableWirelessDebugging(usesAdb: Boolean, refusalStands: Boolean): Boolean = usesAdb && !refusalStands

    /** Spaces early checks by [MIN_GAP_MS]. Thread-safe. */
    class Gate(private val minGapMs: Long = MIN_GAP_MS) {
        private var lastAdmittedMs = -1L

        @Synchronized
        fun admit(nowMs: Long): Boolean {
            if (lastAdmittedMs >= 0 && nowMs - lastAdmittedMs < minGapMs) return false
            lastAdmittedMs = nowMs
            return true
        }
    }
}
