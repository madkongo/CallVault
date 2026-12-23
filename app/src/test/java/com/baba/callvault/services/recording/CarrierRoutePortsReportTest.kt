/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.callswitch.MixAnswer
import com.baba.callvault.services.recording.callswitch.NearKnowledge
import com.baba.callvault.services.recording.callswitch.ProbeState
import com.baba.callvault.services.recording.callswitch.RouteDecision
import com.baba.callvault.services.recording.callswitch.RouteAction
import com.baba.callvault.services.recording.callswitch.RouteReason
import com.baba.callvault.services.recording.callswitch.RouteState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D3 r3 (BabApps #393): what the app says in a tester's report and what it reads from the user's setting, through the real RecordingForegroundService's
 * ports. The lines are captured where the ports write them ([com.baba.callvault.services.recording.callswitch.CarrierRoutePorts] `sink`), so a line that
 * nothing calls would fail here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierRoutePortsReportTest {
    private val lines = ArrayList<String>()
    private val notices = ArrayList<Int>()

    @After fun tearDown() { unmockkObject(RecorderConnection) }

    private fun ports(): Pair<com.baba.callvault.services.recording.callswitch.CarrierRoutePorts, AppPreferences> {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        val prefs = AppPreferences(service)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        val engine = mockk<AudioRecordingEngine>(relaxed = true)
        every { engine.isLocalFallback } returns false
        every { engine.routeCallToken } returns 7L
        mockkObject(RecorderConnection)
        every { RecorderConnection.service } returns mockk<IRecorderService>(relaxed = true).also { every { it.recorderApiLevel() } returns 9 }
        val p = service.carrierPorts(RecordingServiceState.Active(engine, false, mockk(relaxed = true)), sink = { lines += it.render() }, notice = { notices += it })
        return p to prefs
    }

    @Test fun `the first read says the call's start, the carrier uid set and the near decision as the app sees it, once each`() {
        val (p, _) = ports()
        p.readInputs(RouteState(), ProbeState.NOT_RUN)
        p.readInputs(RouteState(), ProbeState.NOT_RUN)
        assertEquals(1, lines.count { it.startsWith("call switch start:") })
        assertEquals(1, lines.count { it.startsWith("carrier uids:") })
        // No learned map on this phone: the near channel is UNKNOWN (R1-3), said once with its reason, and the near test says it was not run (an earpiece call).
        assertEquals(lines.toString(), 1, lines.count { it.startsWith("near decision:") && it.contains("NO_MAP") })
        assertEquals(lines.toString(), 1, lines.count { it.startsWith("near test: no answer") })
    }

    @Test fun `with the user's opt-out off the mix reads USER_OFF and the recorder is not asked`() {
        val (p, prefs) = ports()
        prefs.setWifiBothSidesEnabled(false)
        val i = p.readInputs(RouteState(), ProbeState.NOT_RUN)
        assertEquals(MixAnswer.USER_OFF, i.mix)
        assertEquals(NearKnowledge.UNKNOWN, i.near)
    }

    @Test fun `a declared failure blocked by the opt-out names the setting, any other lost far side keeps the one-sided notice`() {
        val (p, _) = ports()
        p.declare(RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.USER_OFF), 21_000, 0)
        p.declare(RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.PROBE_SILENT), 21_000, 0)
        p.declare(RouteDecision(RouteAction.DECLARE, RouteReason.NO_SIDE_NO_MIC), 21_000, 0)
        assertEquals(
            listOf(com.baba.callvault.R.string.wifi_call_one_sided_setting_off, com.baba.callvault.R.string.wifi_call_one_sided, com.baba.callvault.R.string.wifi_call_not_recorded),
            notices,
        )
        assertTrue(lines.toString(), lines.count { it.startsWith("route failed") } == 3)
        assertFalse(lines.any { it.contains("uid=") })
    }

    @Test fun `701 the ten-second level lines go to the shared file only, a level line of a change and every other route line to the decisions`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val log = com.baba.callvault.services.recording.callswitch.CallSwitchLog
        fun decisions() = com.baba.callvault.system.diagnostics.CallDecisionJournal.readForReport(app).orEmpty()
        fun shared() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(app).orEmpty()
        log.write(app, log.vcLevels(com.baba.callvault.services.recording.callswitch.CallSwitchLog.LevelsWhen.EVERY, 11, 12, 10_000))
        log.write(app, log.vcLevels(com.baba.callvault.services.recording.callswitch.CallSwitchLog.LevelsWhen.START, 21, 22, 1_000))
        assertTrue(shared(), "vc levels: EVERY" in shared() && "vc levels: START" in shared())
        assertFalse(decisions(), "vc levels: EVERY" in decisions())
        assertTrue(decisions(), "vc levels: START" in decisions())
        // The real ports write through it: a report's first route lines are decisions.
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        val engine = mockk<AudioRecordingEngine>(relaxed = true); every { engine.isLocalFallback } returns false
        mockkObject(RecorderConnection); every { RecorderConnection.service } returns null
        service.carrierPorts(RecordingServiceState.Active(engine, false, mockk(relaxed = true))).readInputs(RouteState(), ProbeState.NOT_RUN)
        assertTrue(decisions(), "call switch start:" in decisions())
    }
}
