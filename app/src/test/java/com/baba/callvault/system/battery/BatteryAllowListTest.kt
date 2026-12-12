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
import com.baba.callvault.system.battery.BatteryAllowList.ApplyResult
import com.baba.callvault.system.battery.BatteryAllowList.State
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #421 part 3: the recorder (shell) may put CallVault on the battery allow-list ONCE, never against the user.
 * The persisted decision runs through the real [BatteryAllowList.runOnce] and the real store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BatteryAllowListTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Fake(
        var exempt: Boolean? = false,
        var updatedSinceInstall: Boolean = false,
        var setupDone: Boolean = true,
        var callUp: Boolean = false,
        var recorderUp: Boolean = true,
        var answer: RecorderWriteAnswer = RecorderWriteAnswer.OK,
        var nowMs: Long = 1_000_000L,
        var exemptAfterApply: Boolean = true,
        var duringApply: () -> Unit = {},
    ) : BatteryAllowList.Probes {
        var applies = 0
        override fun exempt() = exempt
        override fun updatedSinceInstall() = updatedSinceInstall
        override fun setupDone() = setupDone
        override fun callUp() = callUp
        override fun recorderUp() = recorderUp
        override fun now() = nowMs
        override fun apply(): ApplyResult {
            applies++
            duringApply()
            if (answer == RecorderWriteAnswer.OK) exempt = exemptAfterApply
            return ApplyResult(answer, RecorderSaid.line(producerAnswer(answer), "com.baba.callvault"))
        }
    }

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_battery_allowlist", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "usb_debugging_events.txt").delete()
        BatteryAllowList.forgetForTest()
    }

    private fun log() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun decide(
        exempt: Boolean? = false, state: State = State(), setupDone: Boolean = true,
        callUp: Boolean = false, recorderUp: Boolean = true, now: Long = 1_000_000L,
    ) = BatteryAllowList.decide(exempt, state, setupDone, callUp, recorderUp, now)

    // ---- pure decision ----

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
    fun `once on, once applied, declined, or left by the user it is never applied`() {
        for (s in listOf(
            State(everOn = true), State(appliedOnce = true), State(userOff = true), State(setupDeclined = true), State(pendingAsk = true),
        )) assertEquals(s.toString(), Action.NONE, decide(state = s).action)
    }

    @Test
    fun `never during a call, before setup, or without a recorder`() {
        assertEquals(Action.NONE, decide(callUp = true).action)
        assertEquals(Action.NONE, decide(setupDone = false).action)
        assertEquals(Action.NONE, decide(recorderUp = false).action)
    }

    @Test
    fun `failed writes back off for a day and stop after three`() {
        val s = State(tries = 1, lastTryAt = 1_000_000L)
        assertEquals(Action.NONE, decide(state = s, now = 1_000_000L + 1000).action)
        assertEquals(Action.APPLY, decide(state = s, now = 1_000_000L + BatteryAllowList.RETRY_AFTER_TRY_MS + 1).action)
        assertEquals(Action.NONE, decide(state = State(tries = BatteryAllowList.MAX_TRIES), now = Long.MAX_VALUE / 2).action)
    }

    // ---- through the real run and store ----

    @Test
    fun `setup applies once, remembers it, and logs the reason`() {
        val p = Fake()
        BatteryAllowList.runOnce(context, p)
        assertEquals(1, p.applies)
        val s = BatteryAllowList.load(context)
        assertTrue(s.appliedOnce)
        assertTrue(s.everOn)
        assertTrue(log(), log().contains("battery allow-list: applied by the recorder"))
    }

    @Test
    fun `any off after the first apply is the user's, even after an app update`() {
        val p = Fake()
        BatteryAllowList.runOnce(context, p)
        p.exempt = false
        p.updatedSinceInstall = true // an update does not reset the list, so it is no evidence
        repeat(3) { p.nowMs += 60_000; BatteryAllowList.runOnce(context, p) }
        assertEquals(1, p.applies)
        assertTrue(BatteryAllowList.load(context).userOff)
        assertTrue(log(), log().contains("left off"))
    }

    @Test
    fun `an accepted write the phone did not keep is not repeated`() {
        val p = Fake(exemptAfterApply = false)
        BatteryAllowList.runOnce(context, p)
        p.nowMs += 3 * BatteryAllowList.RETRY_AFTER_TRY_MS
        BatteryAllowList.runOnce(context, p)
        assertEquals(1, p.applies)
    }

    @Test
    fun `an install that predates the feature is the user's and is never applied`() {
        val p = Fake(updatedSinceInstall = true, exempt = false)
        BatteryAllowList.runOnce(context, p)
        BatteryAllowList.runOnce(context, p)
        assertEquals(0, p.applies)
        assertTrue(BatteryAllowList.load(context).userOff)
        assertTrue(log(), log().contains("existing install"))
    }

    @Test
    fun `an install that predates the feature and already reads on is just recorded`() {
        val p = Fake(updatedSinceInstall = true, exempt = true)
        BatteryAllowList.runOnce(context, p)
        val s = BatteryAllowList.load(context)
        assertEquals(0, p.applies)
        assertTrue(s.everOn)
        assertFalse(s.userOff)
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
        BatteryAllowList.noteSetupResult(context, exempt = true)
        val p = Fake()
        BatteryAllowList.runOnce(context, p)
        assertEquals(0, p.applies)
        assertTrue(BatteryAllowList.load(context).everOn)
    }

    @Test
    fun `a Home card tap is judged at the next look, not at the tap`() {
        val p = Fake()
        BatteryAllowList.markUserAsked(context) // the tap: still off, the user is in the system prompt
        assertEquals(0, p.applies)
        BatteryAllowList.runOnce(context, p) // back in the app, still off: that was a decline
        assertEquals(0, p.applies)
        assertTrue(BatteryAllowList.load(context).setupDeclined)
    }

    @Test
    fun `a Home card tap that ends in on is recorded as on`() {
        val p = Fake()
        BatteryAllowList.markUserAsked(context)
        p.exempt = true
        BatteryAllowList.runOnce(context, p)
        assertTrue(BatteryAllowList.load(context).everOn)
        assertEquals(0, p.applies)
    }

    @Test
    fun `the user's decline landing during the write is not lost, and the write is not repeated`() {
        // noteSetupResult runs on an IO thread while the pass is inside the binder call: both writers' fields survive.
        val p = Fake(duringApply = { BatteryAllowList.noteSetupResult(context, exempt = false) })
        BatteryAllowList.runOnce(context, p)
        val s = BatteryAllowList.load(context)
        assertTrue("the decline", s.setupDeclined)
        assertTrue("the apply", s.appliedOnce)
    }

    @Test
    fun `a decline that lands between the first look and the write stops the write`() {
        var looks = 0
        val p = object : BatteryAllowList.Probes by Fake() {
            override fun setupDone(): Boolean { if (++looks == 2) BatteryAllowList.noteSetupResult(context, exempt = false); return true }
        }
        BatteryAllowList.runOnce(context, p)
        assertFalse(BatteryAllowList.load(context).appliedOnce)
        assertTrue(log(), log().contains("seen just before the write"))
    }

    @Test
    fun `a call that starts right before the write stops it`() {
        val p = object : BatteryAllowList.Probes by Fake() {
            var asked = 0
            override fun callUp(): Boolean { asked++; return asked >= 2 }
        }
        BatteryAllowList.runOnce(context, p)
        assertFalse(BatteryAllowList.load(context).appliedOnce)
        assertTrue(log(), log().contains("call"))
    }

    @Test
    fun `a failed write says not applied, backs off, and is capped at three`() {
        val p = Fake(answer = RecorderWriteAnswer.FAILED)
        BatteryAllowList.runOnce(context, p)
        assertFalse(BatteryAllowList.load(context).appliedOnce)
        assertTrue(log(), log().contains("apply attempted, NOT applied"))
        p.nowMs += 60_000
        BatteryAllowList.runOnce(context, p)
        assertEquals("backed off", 1, p.applies)
        repeat(4) { p.nowMs += BatteryAllowList.RETRY_AFTER_TRY_MS + 1; BatteryAllowList.runOnce(context, p) }
        assertEquals(BatteryAllowList.MAX_TRIES, p.applies)
        assertTrue(log(), log().contains("gave up after"))
    }

    @Test
    fun `a write held back by a call is not counted as a try`() {
        val p = Fake(answer = RecorderWriteAnswer.REFUSED_CALL)
        val counted = object : BatteryAllowList.Probes by p {
            override fun apply() = ApplyResult(RecorderWriteAnswer.REFUSED_CALL, RecorderSaid.line(producerAnswer(RecorderWriteAnswer.REFUSED_CALL), "com.baba.callvault"), counts = false)
        }
        repeat(5) { BatteryAllowList.runOnce(context, counted) }
        assertEquals(0, BatteryAllowList.load(context).tries)
    }

    /** What the recorder's delivery hands the hook: a held-looking recorder with its arrival time. */
    private fun delivered() = com.baba.callvault.server.RecorderConnection.ReadyRecord(
        io.mockk.mockk<com.baba.callvault.server.IRecorderService>(relaxed = true).also { io.mockk.every { it.asBinder() } returns io.mockk.mockk<android.os.IBinder>(relaxed = true) },
        arrivedAt = 0L, byHandover = false,
    )

    @Test
    fun `a fresh recorder binder queues one pass, through the real onDaemonReady hook`() {
        workManagerRule.start(
            androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build(),
        )
        val queued = { androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork("battery-allow-list").get().size }
        com.baba.callvault.onDaemonReady(context, delivered())
        com.baba.callvault.onDaemonReady(context, delivered())
        assertEquals("one pass per connect, each queued behind the last (idempotent)", 2, queued())
    }

    @Test
    fun `order one - resume first finds no recorder, the next resume is not throttled away`() {
        assertTrue(BatteryAllowList.requestPass(context, now = 100_000L))
        BatteryAllowList.runOnce(context, Fake(recorderUp = false)) // that pass found no recorder: the window is given back
        assertTrue(BatteryAllowList.requestPass(context, now = 101_000L))
    }

    @Test
    fun `order two - the recorder-connect pass is never throttled, onResume inside the window is`() {
        // A recorder is there, so a queued pass that runs does not give the window back.
        val binder = io.mockk.mockk<android.os.IBinder>(relaxed = true)
        io.mockk.every { binder.isBinderAlive } returns true
        val recorder = io.mockk.mockk<com.baba.callvault.server.IRecorderService>(relaxed = true)
        io.mockk.every { recorder.asBinder() } returns binder
        com.baba.callvault.server.RecorderConnection.onBinderReceived(recorder)
        try {
            assertTrue(BatteryAllowList.requestPass(context, now = 100_000L)) // onResume ran first and DID find a recorder
            assertFalse("resume inside the window", BatteryAllowList.requestPass(context, now = 101_000L))
            assertTrue("recorder connect, same second", BatteryAllowList.requestPass(context, now = 101_000L, throttled = false))
        } finally {
            com.baba.callvault.server.RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        }
    }

    @Test
    fun `the real onDaemonReady hook asks unthrottled`() {
        BatteryAllowList.requestPass(context, now = System.currentTimeMillis()) // a resume just took the window
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        com.baba.callvault.onDaemonReady(context, delivered())
        assertEquals(1, androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork("battery-allow-list").get().size)
    }

    @Test
    fun `race - the connect pass is queued behind a resume pass that has not finished, not dropped`() {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor { /* nothing runs: the resume pass is still queued */ }.build())
        BatteryAllowList.requestPass(context, now = 100_000L) // resume pass, queued
        BatteryAllowList.requestPass(context, now = 100_500L, throttled = false) // the recorder connects meanwhile
        val n = androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork("battery-allow-list").get().size
        assertEquals("both passes are queued", 2, n)
    }
}

/** The text OUR recorder's BatteryAllowListWrite answers for each answer code (real producer output, never a made-up string). */
private fun producerAnswer(answer: RecorderWriteAnswer): String? {
    val pkg = "com.baba.callvault"
    return when (answer) {
        RecorderWriteAnswer.OK -> com.baba.callvault.server.BatteryAllowListWrite.run(pkg, { null }, { 0 to "Added: $it\n" })
        RecorderWriteAnswer.REFUSED_CALL -> com.baba.callvault.server.BatteryAllowListWrite.run(pkg, { "a recording is running" }, { 0 to "" })
        RecorderWriteAnswer.REFUSED -> com.baba.callvault.server.BatteryAllowListWrite.run("not a package", { null }, { 0 to "" })
        RecorderWriteAnswer.FAILED -> com.baba.callvault.server.BatteryAllowListWrite.run(pkg, { null }, { null })
        RecorderWriteAnswer.ALREADY, RecorderWriteAnswer.UNAVAILABLE -> null
    }
}
