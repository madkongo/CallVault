/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBlockerPolicyTest {

    private val recent = 60_000L

    @Test fun `key reading 1 confirms it with or without a symptom or the package`() {
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ON, false, null))
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ON, true, recent))
    }

    @Test fun `key reading 0 never blocks, whatever the symptom`() {
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlockerPolicy.decide(AutoBlockerKeyRead.OFF, true, recent))
        assertFalse(AutoBlockerPolicy.decide(AutoBlockerKeyRead.OFF, true, recent).blocking)
    }

    @Test fun `a symptom alone does not claim Auto Blocker on a phone without its package`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, false, recent))
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ABSENT, false, recent))
    }

    @Test fun `an unreadable key with the package and a recent symptom is inferred`() {
        val v = AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, recent)
        assertEquals(AutoBlockerVerdict.INFERRED, v)
        assertFalse("an inference changes the message only: nothing stands down on it (round 2, H1)", v.blocking)
    }

    @Test fun `an unreadable key with the package but no symptom says nothing`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, null))
    }

    @Test fun `the inferred verdict ends after the hold so the loop is tried again`() {
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, AutoBlockerPolicy.INFER_HOLD_MS - 1))
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, AutoBlockerPolicy.INFER_HOLD_MS))
    }

    @Test fun `a symptom stamped in the future (clock moved back) is not trusted`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, -5_000L))
    }

    @Test fun `an absent key on a phone with the package is plainly not blocking`() {
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlockerPolicy.decide(AutoBlockerKeyRead.ABSENT, true, recent))
    }

    @Test fun `only a switch-on we made that did not hold is a symptom`() {
        assertTrue(AutoBlockerPolicy.isSymptom(wroteOn = true, adbdAfter = AdbdState.STOPPED))
        assertFalse(AutoBlockerPolicy.isSymptom(wroteOn = true, adbdAfter = AdbdState.RUNNING))
        assertFalse("restarting is not stopped", AutoBlockerPolicy.isSymptom(wroteOn = true, adbdAfter = AdbdState.UNKNOWN))
        assertFalse("a write that did not happen proves nothing", AutoBlockerPolicy.isSymptom(wroteOn = false, adbdAfter = AdbdState.STOPPED))
    }

    @Test fun `revival policy leaves everything alone while Auto Blocker blocks, and says why`() {
        val d = AdbdRevivalPolicy.decideWithReason(
            adbd = AdbdState.STOPPED, usbDebuggingOn = false, wirelessDebuggingOn = false, wifi = WifiState.CONNECTED,
            hasGrant = true, autoBlocked = true,
        )
        assertEquals(AdbdRevival.NOTHING, d.revival)
        assertEquals(AdbdRevivalReason.AUTO_BLOCKER, d.reason)
        val cycle = AdbdRevivalPolicy.decideWithReason(
            adbd = AdbdState.STOPPED, usbDebuggingOn = true, wirelessDebuggingOn = true, wifi = WifiState.CONNECTED,
            hasGrant = true, stoppedStreak = AdbdStoppedStreak(5, 60_000), autoBlocked = true,
        )
        assertEquals("no cycle either", AdbdRevival.NOTHING, cycle.revival)
    }

    @Test fun `the same reads without Auto Blocker still revive`() {
        val d = AdbdRevivalPolicy.decideWithReason(
            adbd = AdbdState.STOPPED, usbDebuggingOn = false, wirelessDebuggingOn = false, wifi = WifiState.CONNECTED,
            hasGrant = true, autoBlocked = false,
        )
        assertEquals(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, d.revival)
    }

    @Test fun `the wiring from reads to the revival decision carries the Auto Blocker flag`() {
        fun reads(blocked: Boolean) = RevivalReads(
            adbdRaw = "stopped", usbOn = false, usbSource = "test", wirelessDebuggingOn = false, wifi = WifiState.CONNECTED,
            hasGrant = true, callerMayEnable = true, userTurnedWirelessDebuggingOff = false,
            shizuku = ShizukuProbe(false, "none"), mode = com.baba.callvault.data.PrivilegedMode.STANDALONE,
            streak = AdbdStoppedStreak(1, 0), autoBlocked = blocked,
        )
        assertEquals(AdbdRevivalReason.AUTO_BLOCKER, AdbdRevivalWiring.decide(reads(true)).decision.reason)
        assertTrue(AdbdRevivalWiring.decide(reads(true)).inputs.contains("autoBlocker=true"))
        assertEquals(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbdRevivalWiring.decide(reads(false)).decision.revival)
    }

    @Test fun `a paired off stands down, only with the package and an unreadable key, and outranks a plain symptom`() {
        assertEquals(AutoBlockerVerdict.PAIRED_OFF, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, recent, recent))
        assertTrue(AutoBlockerVerdict.PAIRED_OFF.blocking)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, false, recent, recent))
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlockerPolicy.decide(AutoBlockerKeyRead.OFF, true, recent, recent))
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlockerPolicy.decide(AutoBlockerKeyRead.UNREADABLE, true, null, AutoBlockerPolicy.INFER_HOLD_MS))
    }

    @Test fun `only the key and the paired off stand anything down, and every named verdict is told`() {
        assertEquals(setOf(AutoBlockerVerdict.CONFIRMED, AutoBlockerVerdict.PAIRED_OFF), AutoBlockerVerdict.entries.filter { it.blocking }.toSet())
        assertEquals(
            setOf(AutoBlockerVerdict.CONFIRMED, AutoBlockerVerdict.PAIRED_OFF, AutoBlockerVerdict.INFERRED),
            AutoBlockerVerdict.entries.filter { it.named }.toSet(),
        )
    }

    @Test fun `the pair detector wants both switches inside the window and a switch-on of ours before them`() {
        val d = PairedOffDetector()
        assertFalse(d.onSwitchChanged(isUsb = true, atMs = 100, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true))
        assertTrue(d.onSwitchChanged(isUsb = false, atMs = 130, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true))
        d.reset()
        d.onSwitchChanged(isUsb = true, atMs = 100, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true)
        assertFalse("outside the window", d.onSwitchChanged(isUsb = false, atMs = 100 + PairedOffDetector.PAIR_WINDOW_MS + 1, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true))
        d.reset()
        d.onSwitchChanged(isUsb = true, atMs = 100, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true)
        assertFalse("the second reads on (our own write)", d.onSwitchChanged(isUsb = false, atMs = 110, ownOnWriteRecent = true, thisReadsOff = false, otherReadsOff = true))
        assertFalse("the first still reads on", d.onSwitchChanged(isUsb = false, atMs = 120, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = false))
        d.reset()
        d.onSwitchChanged(isUsb = true, atMs = 100, ownOnWriteRecent = false, thisReadsOff = true, otherReadsOff = true)
        assertFalse("no switch-on of ours", d.onSwitchChanged(isUsb = false, atMs = 120, ownOnWriteRecent = false, thisReadsOff = true, otherReadsOff = true))
    }

    @Test fun `an off that Auto Blocker explains is not the user's, and is proof the off was not theirs`() {
        fun cause(autoBlockerOff: Boolean, wifi: WifiState = WifiState.CONNECTED, weTurnedItOff: Boolean = false, weTurnedItOn: Boolean = false) =
            WirelessDebuggingOffCause.of(weTurnedItOff, weTurnedItOn, wifi, autoBlockerOff = autoBlockerOff)
        assertEquals("nothing explains it, and nothing proves the user (BabApps #434)", WirelessDebuggingOffCause.UNKNOWN, cause(false))
        assertEquals(WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER, cause(true))
        assertEquals("our own off stays ours", WirelessDebuggingOffCause.OURS, cause(true, weTurnedItOff = true))
        assertEquals(WirelessDebuggingOffCause.ANDROID_REFUSED, cause(true, weTurnedItOn = true))
        assertTrue(WirelessDebuggingReading.isProofOfNonUserOff(WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER))
    }
}
