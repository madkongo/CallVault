/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.HeldCapturesFact
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #396 (GH #92), through the real wiring: [MicOpAutoHeal.checkIdle] over the recorder binder. The idle look says what it
 * found in ONE always-on line and acts on nothing: the heal policy is unchanged (no release, no respawn).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MicOpAutoHealIdleCheckTest {

    private lateinit var context: Context
    private lateinit var service: IRecorderService
    private var opRunning = false
    private var registry = 0
    private var opsDump: String? = null

    private val running = "Current AppOps Service state:\n  Uid 2000:\n    Package com.android.shell:\n      RECORD_AUDIO (allow): \n" +
        "        null=[\n          Access: [cch-s] 2026-09-03 14:39:43.486 (-53ms) duration=+78ms\n          Running start at: +53ms\n        ]\n"
    private val idle = "Uid 2000:\n  Package com.android.shell:\n    RECORD_AUDIO (allow): \n"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MicOpAutoHeal.resetForTest()
        File(context.filesDir, "usb_debugging_events.txt").delete()
        opRunning = false; registry = 0; opsDump = null
        service = mockk(relaxed = true)
        every { service.hostUid() } returns 2000
        every { service.asBinder() } returns mockk<IBinder>(relaxed = true)
        every { service.diagnosticDump("appops_mic", null) } answers { opsDump ?: if (opRunning) running else idle }
        every { service.diagnosticDump(HeldCapturesFact.DUMP_KEY, null) } answers { HeldCapturesFact(registry, false, registry).encode() }
        RecorderConnection.onBinderReceived(service)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        HandoffReceiver.setHeldForTest(null, 0, false)
    }

    private fun idleLines(): List<String> = UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { it.contains("idle check:") }

    @Test
    fun an_op_with_no_call_and_no_capture_of_ours_is_said_once_with_the_holder_and_nothing_is_released() {
        opRunning = true
        MicOpAutoHeal.checkIdle(context)
        val lines = idleLines()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines[0], lines[0].contains("1 recorder microphone op(s) running with no call and no CallVault capture; holder"))
        assertTrue(lines[0], lines[0].contains("com.android.shell"))
        verify(exactly = 0) { service.releaseStrayCaptures() }
        verify(exactly = 0) { service.respawnSuccessor(any(), any()) }
    }

    @Test
    fun the_throttle_holds_a_second_look_inside_the_gap_and_the_same_finding_is_not_said_twice() {
        opRunning = true
        MicOpAutoHeal.checkIdle(context)
        MicOpAutoHeal.checkIdle(context)
        assertEquals(1, idleLines().size)
        verify(exactly = 1) { service.diagnosticDump("appops_mic", null) }
    }

    @Test
    fun a_clean_look_says_nothing_and_a_recurrence_after_a_clean_look_is_said_again() {
        MicOpAutoHeal.checkIdle(context)
        assertEquals(emptyList<String>(), idleLines())
        // Past the throttle (a fresh state), with a stray again.
        IdleStrayCheck.resetForTest()
        opRunning = true
        MicOpAutoHeal.checkIdle(context)
        assertEquals(1, idleLines().size)
    }

    @Test
    fun an_unreadable_op_list_says_nothing_and_a_held_capture_without_an_op_is_said() {
        opsDump = ""
        MicOpAutoHeal.checkIdle(context)
        assertEquals("unknown says nothing", emptyList<String>(), idleLines())
        IdleStrayCheck.resetForTest(); opsDump = null; registry = 2
        MicOpAutoHeal.checkIdle(context)
        val lines = idleLines()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines[0], lines[0].contains("no call and no microphone op, but CallVault holds a capture"))
        verify(exactly = 0) { service.releaseStrayCaptures() }
    }

    @Test
    fun the_decision_table_never_reads_unknown_as_clean_and_never_speaks_during_a_call() {
        val none = HeldCapturesFact(0, false, 0)
        assertEquals(IdleStrayCheck.Verdict.NOT_IDLE, IdleStrayCheck.decide(true, false, 1, none, false))
        assertEquals(IdleStrayCheck.Verdict.NOT_IDLE, IdleStrayCheck.decide(false, true, 1, none, false))
        assertEquals(IdleStrayCheck.Verdict.UNKNOWN, IdleStrayCheck.decide(false, false, null, none, false))
        assertEquals(IdleStrayCheck.Verdict.UNKNOWN, IdleStrayCheck.decide(false, false, 0, null, false))
        assertEquals(IdleStrayCheck.Verdict.CLEAN, IdleStrayCheck.decide(false, false, 0, none, false))
        assertEquals(IdleStrayCheck.Verdict.OP_WITHOUT_OUR_CAPTURE, IdleStrayCheck.decide(false, false, 1, none, false))
        assertEquals(IdleStrayCheck.Verdict.CAPTURE_WITHOUT_OP, IdleStrayCheck.decide(false, false, 0, none, true))
        assertEquals(IdleStrayCheck.Verdict.OP_AND_CAPTURE, IdleStrayCheck.decide(false, false, 1, HeldCapturesFact(1, false, 1), false))
    }

    @Test
    fun the_keep_alive_worker_calls_the_idle_check() {
        val src = File("src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt").takeIf { it.exists() }
            ?: File("app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt")
        assertTrue("MicOpAutoHeal.checkIdle must be called from the keep-alive worker", src.readText().contains("MicOpAutoHeal.checkIdle(applicationContext)"))
        assertFalse(src.readText().contains("MicOpAutoHeal.checkIdle(this)"))
    }
}
