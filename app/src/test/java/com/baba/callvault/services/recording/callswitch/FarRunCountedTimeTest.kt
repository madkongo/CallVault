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

/**
 * G02-D3 r5 (BabApps #393, general review H1): a far channel at exact zero is counted only while the call is ACTIVE and not held, and an IN_CALL / not-managed call never declares a
 * Wi-Fi-call failure on its own. The real [CarrierRoutePorts] under the real [RouteOrchestrator]; only the recorder's answers, the call state and the meter's raw runs are scripted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FarRunCountedTimeTest {
    private val flagProbe = 2
    private val asked = ArrayList<Int>()
    private val lines = ArrayList<String>()
    private val notices = ArrayList<Int>()
    private var now = 0L
    private var raw = 0L
    private var counts: Boolean? = true
    private var countReads = 0
    private var zeroNear = false
    private var probeCode = SwitchCode.HEARD
    private val audio get() = ApplicationProvider.getApplicationContext<Application>().getSystemService(AudioManager::class.java)

    @Before fun setUp() {
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.recorderApiLevel() } returns 9
        every { svc.switchCallSource(any(), any(), any(), any()) } answers {
            val flags = arg<Int>(3); asked += flags
            val code = if (flags == flagProbe) probeCode else SwitchCode.READY
            SwitchReply(code, FarSrc.VC_FAR, NearSrc.VC, 1).encode()
        }
        mockkObject(RecorderConnection); every { RecorderConnection.service } returns svc
        mockkObject(VoipTelephonyGate); every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
    }

    @After fun tearDown() { unmockkAll() }

    private fun route(): RouteOrchestrator {
        val ports = CarrierRoutePorts(
            app = ApplicationProvider.getApplicationContext<Application>(), voipSettingOn = { false }, engineCanSwitch = { true }, callToken = { 7L }, showNotice = { notices += it },
            sink = { lines += it.render() }, clock = { now }, nearChannel = { 0 }, readRuns = { longArrayOf(0, 0, if (zeroNear) raw else 0, raw, raw, 0) }, pause = { now += it },
            countsNow = { countReads++; counts },
        )
        return RouteOrchestrator(ports)
    }

    /** A Wi-Fi call's mode: IN_CALL first (the route sees it), then IN_COMMUNICATION. */
    private fun wifiMode(o: RouteOrchestrator) {
        audio.mode = AudioManager.MODE_IN_CALL
        o.tick()
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    /** One second of the call: the far run has been zero since the start of the stream. */
    private fun second(o: RouteOrchestrator) { now += 1_000; raw += 1_000; o.tick() }

    @Test fun `an IN_CALL carrier call whose far channel is zero for 25 s declares nothing and tells nothing`() {
        audio.mode = AudioManager.MODE_IN_CALL
        val o = route()
        repeat(25) { second(o) }
        assertEquals("an ordinary IN_CALL call forks no call_state read (r6 R2-H1)", 0, countReads)
        assertTrue("no loud notice on an ordinary call: $notices $lines", notices.isEmpty())
        assertEquals(null, o.declared)
        assertTrue(lines.toString(), lines.none { it.startsWith("route failed") })
    }

    @Test fun `an unanswered ring-out under IN_COMMUNICATION is not counted, no probe, no switch, no notice`() {
        counts = false // ALERTING: the far party has not answered
        val o = route(); wifiMode(o)
        repeat(25) { second(o) }
        assertTrue("a ring-out never probes the sink: $asked", flagProbe !in asked)
        assertTrue("and never tells the user a Wi-Fi call failed: $notices $lines", notices.isEmpty())
        assertEquals(null, o.declared)
    }

    @Test fun `a far-side hold of 25 s is not counted and the run restarts when the call resumes`() {
        val o = route(); wifiMode(o)
        repeat(2) { second(o) }
        counts = false
        repeat(25) { second(o) }
        assertTrue("held: nothing probed, nothing told: $asked $notices", flagProbe !in asked && notices.isEmpty())
        counts = true
        repeat(2) { second(o) }
        assertTrue("two counted seconds after the resume are below the 3 s lost-far bound: $asked", flagProbe !in asked)
        repeat(3) { second(o) }
        assertTrue("a far side that stays zero 3 s after the resume is probed: $asked", flagProbe in asked)
    }

    @Test fun `the far run counts from the answer, not from the start of the stream`() {
        counts = false
        val o = route(); wifiMode(o)
        repeat(10) { second(o) }
        counts = true
        var probedAt = -1
        for (t in 1..8) { second(o); if (probedAt < 0 && flagProbe in asked) probedAt = t }
        assertTrue("probed 3 to 4 s after the answer, not at once: $probedAt", probedAt in 3..4)
    }

    @Test fun `under IN_COMMUNICATION the state is read, once a second at most`() {
        val o = route(); wifiMode(o)
        repeat(10) { second(o) }
        assertTrue("read: $countReads", countReads in 1..10)
    }

    @Test fun `a call state that cannot be read counts the run as it is`() {
        counts = null
        val o = route(); wifiMode(o)
        repeat(4) { second(o) }
        assertTrue("an unreadable state counts (design 6.1): $asked", flagProbe in asked)
    }

    @Test fun `a call whose both sides are zero is told it was not recorded, not that only the user's side was`() {
        zeroNear = true
        val o = route(); wifiMode(o)
        // probes keep coming back silent (the far side is gone for good): the declaration at 20 s counted names both sides
        probeCode = SwitchCode.SILENT
        repeat(30) { second(o) }
        assertEquals(notices.toString(), listOf(com.baba.callvault.R.string.wifi_call_not_recorded), notices)
        assertTrue(lines.toString(), lines.any { it.startsWith("route failed reason=NO_SIDE_NO_MIC") })
    }

    @Test fun `a call with the user's side present is told only that one side was recorded`() {
        probeCode = SwitchCode.SILENT
        val o = route(); wifiMode(o)
        repeat(30) { second(o) }
        assertEquals(notices.toString(), listOf(com.baba.callvault.R.string.wifi_call_one_sided), notices)
    }

    @Test fun `the call-state text decides what counts`() {
        fun dump(fg: Int, bg: Int) = "mForegroundCallState=$fg\nmBackgroundCallState=$bg\nmRingingCallState=0\n"
        assertEquals(true, CallCountability.countsFrom(dump(1, 0)))
        assertEquals("alerting is a ring-out", false, CallCountability.countsFrom(dump(4, 0)))
        assertEquals("dialling", false, CallCountability.countsFrom(dump(3, 0)))
        assertEquals("held", false, CallCountability.countsFrom(dump(0, 2)))
        assertEquals("all idle is not a readable answer for a managed call", null, CallCountability.countsFrom(dump(0, 0)))
        assertEquals(null, CallCountability.countsFrom("garbage"))
        assertEquals(null, CallCountability.countsFrom(null))
    }
}
