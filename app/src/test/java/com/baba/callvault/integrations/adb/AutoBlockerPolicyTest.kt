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
        assertTrue(v.blocking)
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
}

/** The worker behind the tick and the key observer: one at a time, and a request during a run is not lost. */
class AutoBlockerWatchTest {
    @Test fun `a request during a run is looked at after it, and runs never overlap`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val runs = java.util.concurrent.atomic.AtomicInteger(0)
        val concurrent = java.util.concurrent.atomic.AtomicInteger(0)
        var overlapped = false
        val done = java.util.concurrent.CountDownLatch(2)
        val watch = AutoBlockerWatch {
            if (concurrent.incrementAndGet() > 1) overlapped = true
            if (runs.incrementAndGet() == 1) { started.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            concurrent.decrementAndGet()
            done.countDown()
        }
        watch.request()
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        watch.request() // arrives while the first run is still going
        watch.request()
        release.countDown()
        assertTrue("the request made during the run is looked at", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(overlapped)
        assertEquals("two requests during a run are one more look", 2, runs.get())
    }

    @Test fun `a failing check does not end the watch`() {
        val ran = java.util.concurrent.CountDownLatch(2)
        var first = true
        val watch = AutoBlockerWatch { ran.countDown(); if (first) { first = false; error("boom") } }
        watch.request()
        Thread.sleep(200)
        watch.request()
        assertTrue(ran.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }
}
