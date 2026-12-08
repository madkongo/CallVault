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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #543 (GitHub #97), through the real wiring ([MicOpAutoHeal.checkIdle] over the recorder binder): the mic op is read ONLY
 * with the filtered "appops_mic". A read that fails or is not an appops dump is UNKNOWN, says why in one always-on line, and never
 * asks for the unfiltered dump (which froze a Samsung S10+ for 4 s, twice, after every call).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MicOpAutoHealOpsReadTest {

    private lateinit var context: Context
    private lateinit var service: IRecorderService
    private var opsAnswer: String? = null
    private var opsThrows = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MicOpAutoHeal.resetForTest()
        IdleStrayCheck.resetForTest()
        File(context.filesDir, "usb_debugging_events.txt").delete()
        opsAnswer = null; opsThrows = false
        service = mockk(relaxed = true)
        every { service.hostUid() } returns 2000
        every { service.asBinder() } returns mockk<IBinder>(relaxed = true)
        every { service.diagnosticDump("appops_mic", null) } answers { if (opsThrows) throw IllegalStateException("binder") else opsAnswer }
        every { service.diagnosticDump(HeldCapturesFact.DUMP_KEY, null) } answers { HeldCapturesFact(0, false, 0).encode() }
        RecorderConnection.onBinderReceived(service)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        HandoffReceiver.setHeldForTest(null, 0, false)
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(context).orEmpty()
    private fun readFailedLines() = log().lines().filter { it.contains("microphone app-op read failed") }

    @Test
    fun a_blank_answer_is_unknown_says_why_once_and_never_asks_for_the_full_dump() {
        opsAnswer = ""
        MicOpAutoHeal.checkIdle(context)
        assertEquals(log(), 1, readFailedLines().size)
        verify(exactly = 0) { service.diagnosticDump("appops_all", any()) }
        assertTrue(log(), log().lines().none { it.contains("idle check:") })
    }

    @Test
    fun error_text_is_unknown_not_nothing_held_and_the_full_dump_is_never_requested() {
        opsAnswer = "Unknown option: --op"
        MicOpAutoHeal.checkIdle(context)
        assertEquals(log(), 1, readFailedLines().size)
        verify(exactly = 0) { service.diagnosticDump("appops_all", any()) }
    }

    @Test
    fun a_binder_failure_is_unknown_and_says_so() {
        opsThrows = true
        MicOpAutoHeal.checkIdle(context)
        assertEquals(log(), 1, readFailedLines().size)
        verify(exactly = 0) { service.diagnosticDump("appops_all", any()) }
    }

    @Test
    fun a_real_filtered_dump_with_a_running_shell_op_is_still_found() {
        opsAnswer = checkNotNull(javaClass.classLoader?.getResourceAsStream("dumpsys_appops_op_record_audio_shell.txt")).bufferedReader().readText()
        MicOpAutoHeal.checkIdle(context)
        assertEquals(log(), 0, readFailedLines().size)
        assertTrue(log(), log().contains("idle check: 1 recorder microphone op(s) running"))
    }

    @Test
    fun a_real_filtered_dump_for_a_root_recorder_is_read_for_uid_0() {
        every { service.hostUid() } returns 0
        opsAnswer = checkNotNull(javaClass.classLoader?.getResourceAsStream("dumpsys_appops_op_record_audio_root.txt")).bufferedReader().readText()
        MicOpAutoHeal.checkIdle(context)
        assertTrue(log(), log().contains("idle check: 1 recorder microphone op(s) running"))
    }

    @Test
    fun a_valid_real_dump_with_no_uid_block_is_nothing_held_and_logs_no_failure() {
        opsAnswer = checkNotNull(javaClass.classLoader?.getResourceAsStream("dumpsys_appops_op_no_entries_op9_real.txt")).bufferedReader().readText()
        MicOpAutoHeal.checkIdle(context)
        assertEquals(log(), 0, readFailedLines().size)
    }
}
