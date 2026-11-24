/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.battery

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.RecorderWriteAnswer
import com.baba.callvault.system.battery.BatteryAllowList.Action
import com.baba.callvault.system.battery.BatteryAllowList.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #421 part 3: the recorder (shell) may put CallVault on the battery allow-list, but never against the user.
 * The persisted decision runs through the real [BatteryAllowList.runOnce] and the real store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BatteryAllowListTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Fake(
        var exempt: Boolean? = false,
        var updateTime: Long = 100L,
        var setupDone: Boolean = true,
        var callUp: Boolean = false,
        var recorderUp: Boolean = true,
        var answer: RecorderWriteAnswer = RecorderWriteAnswer.OK,
        var nowMs: Long = 1_000_000L,
        var exemptAfterApply: Boolean = true,
    ) : BatteryAllowList.Probes {
        var applies = 0
        override fun exempt() = exempt
        override fun updateTime() = updateTime
        override fun setupDone() = setupDone
        override fun callUp() = callUp
        override fun recorderUp() = recorderUp
        override fun now() = nowMs
        override fun apply(): RecorderWriteAnswer {
            applies++
            if (answer == RecorderWriteAnswer.OK) exempt = exemptAfterApply
            return answer
        }
    }

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_battery_allowlist", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "usb_debugging_events.txt").delete()
        BatteryAllowList.forgetForTest()
    }

    private fun log() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()

    // ---- pure decision ----

    private fun decide(
        exempt: Boolean? = false, state: State = State(), update: Long = 100L, setupDone: Boolean = true,
        callUp: Boolean = false, recorderUp: Boolean = true, now: Long = 1_000_000L,
    ) = BatteryAllowList.decide(exempt, state, update, setupDone, callUp, recorderUp, now)

    @Test
    fun `a fresh setup that never had it on applies`() {
        assertEquals(Action.APPLY, decide().action)
    }

    @Test
    fun `already on or unreadable never applies`() {
        assertEquals(Action.NONE, decide(exempt = true).action)
        assertEquals(Action.NONE, decide(exempt = null).action)
    }

    @Test
    fun `the user's off is left off`() {
        assertEquals(Action.NONE, decide(state = State(everOn = true, onUpdateTime = 100L, userOff = true)).action)
        assertEquals(Action.NONE, decide(state = State(setupDeclined = true)).action)
    }

    @Test
    fun `off after it was on with no app update is the user's`() {
        assertEquals(Action.NONE, decide(state = State(everOn = true, onUpdateTime = 100L), update = 100L).action)
    }

    @Test
    fun `off after an app update that came since it was on is reapplied`() {
        assertEquals(Action.APPLY, decide(state = State(everOn = true, onUpdateTime = 100L), update = 200L).action)
    }

    @Test
    fun `never during a call, before setup, or without a recorder`() {
        assertEquals(Action.NONE, decide(callUp = true).action)
        assertEquals(Action.NONE, decide(setupDone = false).action)
        assertEquals(Action.NONE, decide(recorderUp = false).action)
    }

    @Test
    fun `an apply that did not stick is not repeated within a day`() {
        val s = State(lastApplyAt = 1_000_000L)
        assertEquals(Action.NONE, decide(state = s, now = 1_000_000L + 1000).action)
        assertEquals(Action.APPLY, decide(state = s, now = 1_000_000L + BatteryAllowList.RETRY_AFTER_APPLY_MS + 1).action)
    }

    // ---- through the real run and store ----

    @Test
    fun `setup applies once, remembers it, and logs the reason`() {
        val p = Fake()
        BatteryAllowList.runOnce(context, p)
        assertEquals(1, p.applies)
        val s = BatteryAllowList.load(context)
        assertTrue(s.everOn)
        assertEquals(100L, s.onUpdateTime)
        assertTrue(log(), log().contains("battery allow-list: applied"))
    }

    @Test
    fun `the user switching it off afterwards is never undone`() {
        val p = Fake()
        BatteryAllowList.runOnce(context, p) // setup applies
        p.exempt = false // the user turns it off, no app update
        BatteryAllowList.runOnce(context, p)
        BatteryAllowList.runOnce(context, p)
        assertEquals(1, p.applies)
        assertTrue(BatteryAllowList.load(context).userOff)
        assertTrue(log(), log().contains("left off"))
    }

    @Test
    fun `an update that reset it is reapplied once, and a later user off still holds`() {
        val p = Fake()
        BatteryAllowList.runOnce(context, p)
        p.exempt = false; p.updateTime = 200L // the app was updated and the phone dropped it
        p.nowMs += 10_000
        BatteryAllowList.runOnce(context, p)
        assertEquals(2, p.applies)
        p.exempt = false // now the user turns it off, same build
        p.nowMs += 10_000
        BatteryAllowList.runOnce(context, p)
        assertEquals(2, p.applies)
    }

    @Test
    fun `the user's setup decline is remembered and never overridden`() {
        val p = Fake()
        BatteryAllowList.noteSetupResult(context, exempt = false)
        BatteryAllowList.runOnce(context, p)
        assertEquals(0, p.applies)
        assertTrue(BatteryAllowList.load(context).setupDeclined)
    }

    @Test
    fun `a setup grant by the user is remembered as on`() {
        BatteryAllowList.noteSetupResult(context, exempt = true, updateTime = 100L)
        val p = Fake()
        BatteryAllowList.runOnce(context, p)
        assertEquals(0, p.applies)
        assertTrue(BatteryAllowList.load(context).everOn)
    }

    @Test
    fun `a call that starts right before the write stops it`() {
        val p = object : BatteryAllowList.Probes by Fake() {
            var asked = 0
            override fun callUp(): Boolean { asked++; return asked >= 2 }
        }
        BatteryAllowList.runOnce(context, p)
        assertFalse(BatteryAllowList.load(context).everOn)
        assertTrue(log(), log().contains("call"))
    }

    @Test
    fun `a refused or failed write changes nothing and says why`() {
        val p = Fake(answer = RecorderWriteAnswer.FAILED)
        BatteryAllowList.runOnce(context, p)
        assertFalse(BatteryAllowList.load(context).everOn)
        assertTrue(log(), log().contains("FAILED"))
    }

    @Test
    fun `a write the phone ignored is not repeated for a day`() {
        val p = Fake(exemptAfterApply = false)
        BatteryAllowList.runOnce(context, p)
        p.nowMs += 60_000
        BatteryAllowList.runOnce(context, p)
        assertEquals(1, p.applies)
    }

    @Test
    fun `a fresh recorder binder queues one pass, through the real onDaemonReady hook`() {
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build(),
        )
        val queued = { androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork("battery-allow-list").get().size }
        com.baba.callvault.onDaemonReady(context)
        com.baba.callvault.onDaemonReady(context)
        assertEquals("one pass for a burst of reconnects", 1, queued())
    }
}
