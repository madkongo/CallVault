/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.app.Notification
import android.content.Context
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.HeldCapturesFact
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecordingConfigFact
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ReleasedCapture
import com.baba.callvault.server.StrayReleaseReport
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #414, through the real wiring: [MicOpAutoHeal.checkAndHeal] -> [MicOpHealPolicy] -> [MicOpHealRunner] -> the
 * recorder binder, with only the binder faked. No microphone op is running; a capture is still registered with the recorder
 * (or held by the app's handoff proxy). The release used to run only when an op was running.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MicOpAutoHealStrayCaptureTest {

    private lateinit var context: Context
    private lateinit var service: IRecorderService

    /** What the fake recorder still has registered; the release empties it, as the real registry does. */
    private var registry = 0
    private var handoffHeld = false
    private var releaseWorks = true
    private var releaseThrows = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MicOpAutoHeal.resetForTest()
        File(context.filesDir, "usb_debugging_events.txt").delete()
        registry = 0; handoffHeld = false; releaseWorks = true; releaseThrows = false
        service = mockk(relaxed = true)
        every { service.hostUid() } returns 2000
        every { service.asBinder() } returns mockk<IBinder>(relaxed = true)
        // No microphone op is running: a dump with a package and no "Running start at:" line.
        every { service.diagnosticDump("appops_mic", null) } returns "Uid 2000:\n  Package com.android.shell:\n    RECORD_AUDIO (allow): \n"
        every { service.diagnosticDump(HeldCapturesFact.DUMP_KEY, null) } answers { HeldCapturesFact(registry, handoffHeld, registry).encode() }
        every { service.releaseStrayCaptures() } answers {
            if (releaseThrows) error("binder died")
            val released = registry
            if (releaseWorks) { registry = 0; handoffHeld = false }
            StrayReleaseReport(
                2000, 100, null, setOf(7), List(released) { ReleasedCapture("direct", 7, false, null) }, 0,
                listOf(RecordingConfigFact(2000, 100, 7, 1)), if (releaseWorks) emptyList() else listOf(RecordingConfigFact(2000, 100, 7, 1)),
            ).encode()
        }
        every { service.respawnSuccessor(any(), any()) } returns "refused: test"
        RecorderConnection.onBinderReceived(service)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        HandoffReceiver.setHeldForTest(null, 0, false)
        SharedStatusNotice.release(SharedStatusNotice.Owner.CARRIER)
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test
    fun a_registered_capture_with_no_op_is_released_in_place_and_the_inputs_are_logged() {
        registry = 1

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        verify(exactly = 1) { service.releaseStrayCaptures() }
        verify(exactly = 0) { service.respawnSuccessor(any(), any()) }
        val log = log()
        assertTrue(log, log.contains("mic heal: after the carrier recording: 0 recorder microphone op(s) running, registered capture(s) in the recorder: 1 (registry 1"))
        assertTrue(log, log.contains("-> RELEASE_STRAY"))
        assertTrue(log, log.contains("mic heal:") && log.contains("0 recorder microphone op(s)"))
        assertTrue(log, log.contains("registered capture(s) in the recorder: 1"))
        assertTrue(log, log.contains("app handoff proxy held=false"))
        assertTrue(log, log.contains("captures released (RELEASE_IN_PLACE)"))
        assertFalse("no op was running, so the indicator is not what was cleared: $log", log.contains("the microphone indicator is clear"))
    }

    @Test
    fun a_held_handoff_record_in_the_recorder_counts_too() {
        handoffHeld = true

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        verify(exactly = 1) { service.releaseStrayCaptures() }
        assertTrue(log(), log().contains("captures released (RELEASE_IN_PLACE)"))
    }

    @Test
    fun the_apps_own_handoff_proxy_with_no_op_is_released_through_the_real_receiver() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        assertFalse("the proxy is dropped", HandoffReceiver.holdsCapture())
        assertTrue(log(), log().contains("app handoff proxy held=true"))
        assertTrue(log(), log().contains("app side:"))
    }

    @Test
    fun nothing_registered_and_no_op_does_nothing() {
        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        verify(exactly = 0) { service.releaseStrayCaptures() }
        assertTrue(log(), log().contains("NOTHING_HELD"))
    }

    @Test
    fun a_recorder_that_cannot_report_its_captures_is_logged_as_unknown_and_left_alone() {
        every { service.diagnosticDump(HeldCapturesFact.DUMP_KEY, null) } returns null

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        verify(exactly = 0) { service.releaseStrayCaptures() }
        assertTrue(log(), log().contains("registered capture(s) in the recorder: unknown"))
    }

    @Test
    fun a_call_in_progress_is_never_released() {
        registry = 1
        SharedStatusNotice.claim(SharedStatusNotice.Owner.CARRIER, Notification())

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        verify(exactly = 0) { service.releaseStrayCaptures() }
        assertTrue(log(), log().contains("CALL_ACTIVE"))
    }

    @Test
    fun with_the_recorder_binder_down_the_check_leaves_things_as_before() {
        registry = 1
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        verify(exactly = 0) { service.releaseStrayCaptures() }
        assertTrue(log(), log().contains("could not read the microphone app-op; leaving it"))
    }

    @Test
    fun a_release_that_fails_never_replaces_the_recorder_and_says_so_without_the_indicator_text() {
        registry = 1
        releaseWorks = false

        repeat(3) { MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING) }

        verify(exactly = 3) { service.releaseStrayCaptures() }
        verify(exactly = 0) { service.respawnSuccessor(any(), any()) }
        val log = log()
        assertTrue(log, log.contains("could not release a leftover microphone capture"))
        assertTrue(log, log.contains("the captures could not be released"))
        assertFalse(log, log.contains("The microphone indicator is still on"))
        assertFalse(log, log.contains("respawn"))
    }

    @Test
    fun a_failed_stray_release_keeps_the_check_pending_for_the_next_trigger() {
        registry = 1
        releaseWorks = false

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        assertTrue(log(), log().contains("keeping the check pending"))
    }

    @Test
    fun a_failed_stray_release_does_not_touch_the_problem_the_user_is_shown() {
        registry = 1
        releaseWorks = false
        com.baba.callvault.data.AppPreferences(context).setMicHealProblem("OTHER_SHELL_PROCESS:1")

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        org.junit.Assert.assertEquals("OTHER_SHELL_PROCESS:1", com.baba.callvault.data.AppPreferences(context).getMicHealProblem())
    }

    @Test
    fun the_start_line_says_the_recorder_is_never_restarted_for_a_leftover_capture() {
        registry = 1

        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        val log = log()
        assertTrue(log, log.contains("never restarted for it"))
        assertFalse(log, log.contains("the recorder is replaced only if that fails"))
    }

    @Test
    fun a_stray_that_stays_is_not_rechecked_by_a_trigger_within_fifteen_minutes() {
        registry = 1
        releaseWorks = false
        MicOpAutoHeal.checkAndHeal(context, CheckAfter.CARRIER_RECORDING)

        MicOpAutoHeal.onWayBackMayHaveAppeared(context, MicOpHealPolicy.Trigger.SCREEN_ON)
        Thread.sleep(1_500)

        verify(exactly = 1) { service.releaseStrayCaptures() }
    }
}
