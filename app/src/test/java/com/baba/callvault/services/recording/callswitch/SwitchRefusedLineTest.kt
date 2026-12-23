/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import android.app.Application
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.FarSrc
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.NearSrc
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.SwitchReply
import com.baba.callvault.services.recording.VoipTelephonyGate
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #701 point 8: a far-side switch that did not happen says what the recorder answered or what was thrown; the real ports under the real orchestrator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwitchRefusedLineTest {
    private val lines = ArrayList<String>()
    private var now = 0L
    private var raw = 0L
    private var openAnswer: () -> String? = { SwitchReply(SwitchCode.REFUSED_OTHER_CAPTURE, FarSrc.VC_FAR, NearSrc.VC, 1).encode() }
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        CallSwitchEnable.overrideForTest(true)
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.recorderApiLevel() } returns 9
        every { svc.switchCallSource(any(), any(), any(), any()) } answers {
            when (arg<Int>(3)) {
                2 -> SwitchReply(SwitchCode.HEARD, FarSrc.VC_FAR, NearSrc.VC, 1).encode() // the probe
                8 -> openAnswer() // the candidate's open
                else -> SwitchReply(SwitchCode.READY, FarSrc.VC_FAR, NearSrc.VC, 1).encode()
            }
        }
        mockkObject(RecorderConnection); every { RecorderConnection.service } returns svc
        mockkObject(VoipTelephonyGate); every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
    }

    @After fun tearDown() { unmockkAll() }

    /** [seconds] of a Wi-Fi call whose far side is silent on VOICE_CALL. */
    private fun call(seconds: Int) {
        val ports = CarrierRoutePorts(
            app = app, voipSettingOn = { false }, engineCanSwitch = { true }, callToken = { 7L }, showNotice = {}, sink = { lines += it.render() }, clock = { now },
            nearChannel = { 0 }, readRuns = { longArrayOf(0, 0, 0, raw, raw, 0) }, pause = { now += it }, countsNow = { true },
        )
        val o = RouteOrchestrator(ports)
        val audio = app.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_CALL; o.tick()
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        repeat(seconds) { now += 1_000; raw += 1_000; o.tick() }
    }

    private fun refused() = lines.filter { it.startsWith("switch refused:") }

    @Test fun `a refused open is told with the ask and the recorder's code`() {
        call(seconds = 7)
        assertTrue("$lines", refused().isNotEmpty())
        assertEquals("switch refused: to=SINK result=REFUSED step=OPEN code=REFUSED_OTHER_CAPTURE", refused().first())
    }

    @Test fun `an open the recorder did not answer is told as unknown`() {
        openAnswer = { null }
        call(seconds = 7)
        assertTrue("$lines", refused().isNotEmpty())
        assertEquals("switch refused: to=SINK result=UNKNOWN step=OPEN code=NO_ANSWER", refused().first())
    }

    private class Ports(private val switch: () -> SwitchResult) : RoutePorts {
        var now = 0L
        val told = ArrayList<String>()
        override fun nowMs() = now
        override fun readInputs(state: RouteState, probe: ProbeState) = RouteOrchestratorTest.base(4_000).copy(probe = probe, nowMs = now)
        override fun probe() = ProbeState.HEARD
        override fun switchTo(far: FarChoice): SwitchResult = switch()
        override fun closeCandidate() {}
        override fun declare(decision: RouteDecision, lostMs: Long, switches: Int) {}
        override fun logStay(decision: RouteDecision) {}
        override fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int) {}
        override fun logSwitchRefused(to: FarChoice, result: SwitchResult, threw: Throwable?) {
            told += (threw?.let { CallSwitchLog.switchThrew(to, it) } ?: CallSwitchLog.switchRefused(to, result, CallSwitchLog.SwitchStep.SELECT, null)).render()
        }
    }

    @Test fun `a switch that threw names the class only`() {
        val p = Ports { throw SecurityException("Dana Cohen") }
        val o = RouteOrchestrator(p)
        repeat(3) { o.tick(); p.now += 1_000 }
        assertTrue("${p.told}", p.told.isNotEmpty())
        assertTrue(p.told.first(), p.told.first().startsWith("switch refused: to=SINK threw=SecurityException") && "Dana" !in p.told.first())
    }

    @Test fun `a refusal on every try is told a bounded number of times`() {
        val p = Ports { SwitchResult.REFUSED }
        val o = RouteOrchestrator(p)
        repeat(600) { o.tick(); p.now += 1_000 }
        assertTrue("${p.told.size}", p.told.size in 1..SwitchThresholds.MAX_PROBES)
    }
}
