/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.FarSrc
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.NearSrc
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.SwitchReply
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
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
 * G02-D3 round 4 (BabApps #393): the JOIN between the route and the recorder. The ports are the real [CarrierRoutePorts]; the recorder is a scripted binder that records what it is
 * asked (target, token, flags), so every claim here is about what actually crosses to the recorder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierRoutePortsJoinTest {
    private data class Ask(val target: String, val token: Long, val flags: Int)

    private val asked = ArrayList<Ask>()
    private val seqs = ArrayList<Int>()
    private val lines = ArrayList<String>()
    private val notices = ArrayList<Int>()
    private var now = 0L
    private var script: (Ask) -> SwitchReply = { reply(SwitchCode.OK, FarSrc.VC_FAR) }
    private var runs: LongArray = longArrayOf(0, 0, 0, 0, 0, 0)
    private var handoff = false
    private var k1Accepts = true
    private val k1Sources = ArrayList<String>()
    private var speaker: Boolean? = false
    private val published = ArrayList<List<SourceSpan>>()

    private fun reply(code: SwitchCode, far: FarSrc, seq: Int = 1) = SwitchReply(code, far, NearSrc.VC, seq)

    @Before fun setUp() {
        com.baba.callvault.services.recording.handoff.TakeoverSwitch.forceForTest(true) // K1 is OFF in 2.5.2; its code keeps being tested for 2.5.3
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.recorderApiLevel() } returns 9
        every { svc.switchCallSource(any(), any(), any(), any()) } answers {
            val a = Ask(firstArg(), secondArg(), arg(3)); asked += a; seqs += thirdArg<Int>(); script(a).encode()
        }
        mockkObject(RecorderConnection)
        every { RecorderConnection.service } returns svc
    }

    @After fun tearDown() { unmockkObject(RecorderConnection); com.baba.callvault.services.recording.handoff.TakeoverSwitch.forceForTest(null) }

    private fun ports(near: Int? = 1, token: Long = 0x777L) = CarrierRoutePorts(
        app = ApplicationProvider.getApplicationContext<Application>(),
        voipSettingOn = { false }, engineCanSwitch = { true }, callToken = { token }, showNotice = { notices += it },
        sink = { lines += it.render() }, clock = { now }, nearChannel = { near }, readRuns = { runs },
        isHandoffCall = { handoff }, endSegment = { src -> k1Sources += src; k1Accepts }, pause = { now += it }, speakerOn = { speaker },
        publishSpans = { published += it },
    )

    private val flagCheck = 1; private val flagProbe = 2; private val flagOpen = 8; private val flagClose = 16

    @Test fun `every ask that can lead to a switch names the user's channel and the carrier set, and carries the call's token`() {
        val p = ports(near = 1)
        p.readInputs(RouteState(), ProbeState.NOT_RUN)
        p.probe(); p.closeCandidate()
        script = { a -> if (a.flags == flagOpen) reply(SwitchCode.OK, FarSrc.VC_FAR) else reply(SwitchCode.OK, if (a.target.startsWith("SINK")) FarSrc.SINK else FarSrc.VC_FAR) }
        p.switchTo(FarChoice.SINK); p.switchTo(FarChoice.VC_FAR)
        assertTrue(asked.toString(), asked.isNotEmpty() && asked.all { it.target.contains(";near=1") })
        assertTrue("the sink asks carry the uid set: $asked", asked.filter { it.target.startsWith("SINK") }.all { it.target.contains(";uids=") && it.target.contains(";ims=") })
        assertTrue("every ask carries the call's token: $asked", asked.all { it.token == 0x777L })
        assertEquals("a check told the recorder the user's channel before anything else", flagCheck, asked.first().flags)
    }

    @Test fun `with the user's channel unknown nothing is switched, the recorder is asked no switch, and the report says why`() {
        val p = ports(near = null)
        val i = p.readInputs(RouteState(), ProbeState.NOT_RUN)
        assertEquals(NearKnowledge.UNKNOWN, i.near)
        assertEquals(SwitchResult.REFUSED, p.switchTo(FarChoice.SINK))
        assertEquals(SwitchResult.REFUSED, p.switchTo(FarChoice.VC_FAR))
        assertTrue("no ask can select or open a sink on a guess: $asked", asked.none { it.flags == 0 || it.flags == flagOpen })
        assertTrue(asked.toString(), asked.none { it.target.contains("near=") })
        assertEquals(lines.toString(), 1, lines.count { it.startsWith("near decision:") && it.contains("NO_MAP") })
        assertEquals(lines.toString(), 1, lines.count { it.startsWith("near test: no answer (NOT_RUN)") })
    }

    @Test fun `on the speaker the near test says so, and an unreadable route says so`() {
        speaker = true
        ports(near = null).readInputs(RouteState(), ProbeState.NOT_RUN)
        assertTrue(lines.toString(), lines.any { it == "near test: no answer (SPEAKER)" })
        lines.clear(); speaker = null
        ports(near = null).readInputs(RouteState(), ProbeState.NOT_RUN)
        assertTrue(lines.toString(), lines.any { it == "near test: no answer (ROUTE_UNREADABLE)" })
    }

    @Test fun `the six runs reach the decision, and a recorder with fewer is runs unsupported, never zero`() {
        runs = longArrayOf(0, 0, 100, 5_000, 5_000, 0)
        val p = ports(near = 0)
        val i = p.readInputs(RouteState(), ProbeState.NOT_RUN)
        assertEquals(5_000L, i.vcFarRunMs)
        assertEquals(NearKnowledge.MAP_LEARNED, i.near)
        assertFalse("VOICE_CALL's far has been at zero for 5 s: no recent sound", i.vcFarHasRecentSound)
        runs = longArrayOf(0, 0, 0, 1_500, 1_500, 0)
        assertTrue(ports(near = 0).readInputs(RouteState(), ProbeState.NOT_RUN).vcFarHasRecentSound)
        for (none in listOf(longArrayOf(0, 0), longArrayOf(0, 0, -1, -1, -1, -1))) {
            runs = none
            assertEquals(NearKnowledge.RUNS_UNSUPPORTED, ports(near = 0).readInputs(RouteState(), ProbeState.NOT_RUN).near)
        }
    }

    @Test fun `a direct call opens the sink candidate, then selects it, and a recorder with no composite is a refusal that asks for no takeover`() {
        script = { a -> if (a.flags == 0) reply(SwitchCode.OK, FarSrc.SINK) else reply(SwitchCode.OK, FarSrc.VC_FAR) }
        assertEquals(SwitchResult.OK, ports().switchTo(FarChoice.SINK))
        assertEquals(listOf(flagOpen, 0), asked.map { it.flags })
        asked.clear()
        script = { reply(SwitchCode.REFUSED_NO_COMPOSITE, FarSrc.VC_FAR) }
        handoff = false
        assertEquals(SwitchResult.REFUSED, ports().switchTo(FarChoice.SINK))
        assertTrue("a direct call never asks for K1: $k1Sources", k1Sources.isEmpty())
    }

    @Test fun `a handoff call asks for K1 with the COMPOSITE source naming the user's channel and the carrier set, and is done when the recorder says the sink is the far source`() {
        handoff = true
        var polls = 0
        script = { a ->
            when {
                a.flags == flagOpen -> reply(SwitchCode.REFUSED_NO_COMPOSITE, FarSrc.VC_FAR)
                a.flags == flagCheck -> if (++polls >= 3) reply(SwitchCode.READY, FarSrc.SINK) else reply(SwitchCode.READY, FarSrc.VC_FAR)
                else -> reply(SwitchCode.ERROR, FarSrc.VC_FAR)
            }
        }
        val p = ports(near = 1)
        assertEquals(SwitchResult.OK, p.switchTo(FarChoice.SINK))
        assertEquals(1, k1Sources.size)
        assertTrue(k1Sources[0], k1Sources[0].startsWith("COMPOSITE;near=1;uids=") && k1Sources[0].contains(";ims="))
        assertEquals("three polls, 250 ms apart, on the route's own clock", 3, polls)
        p.logSwitchDone(FarChoice.SINK, 0)
        assertTrue(lines.toString(), lines.last().startsWith("switch result: SINK") && lines.last().contains("proof=PROVEN") && lines.last().contains("gate=PENDING"))
    }

    @Test fun `K1 refused by the receiver is a refusal and polls nothing, and a recorder that never shows the sink within the bound is UNKNOWN, not done`() {
        handoff = true
        script = { a -> if (a.flags == flagOpen) reply(SwitchCode.REFUSED_NO_COMPOSITE, FarSrc.VC_FAR) else reply(SwitchCode.READY, FarSrc.VC_FAR) }
        k1Accepts = false
        assertEquals(SwitchResult.REFUSED, ports().switchTo(FarChoice.SINK))
        assertTrue("no poll after a refused request: $asked", asked.none { it.flags == flagCheck })
        k1Accepts = true; asked.clear(); now = 0
        assertEquals(SwitchResult.UNKNOWN, ports().switchTo(FarChoice.SINK))
        assertTrue("the wait ended at the app's bound: $now", now >= SwitchThresholds.K1_APP_BOUND_MS)
    }

    @Test fun `a token the recorder calls stale is a refused switch in a direct call too`() {
        script = { reply(SwitchCode.REFUSED_STALE_CALL, FarSrc.VC_FAR) }
        assertEquals(SwitchResult.REFUSED, ports().switchTo(FarChoice.SINK))
    }

    @Test fun `a recorder that deselected the sink by itself is read as a foreign player, only while the sink is the chosen far`() {
        script = { reply(SwitchCode.READY, FarSrc.VC_FAR) }
        val p = ports(near = 0)
        assertTrue(p.readInputs(RouteState(far = FarChoice.SINK), ProbeState.NOT_RUN).foreignPlayerSeen)
        assertFalse(p.readInputs(RouteState(far = FarChoice.VC_FAR), ProbeState.NOT_RUN).foreignPlayerSeen)
        script = { reply(SwitchCode.READY, FarSrc.SINK) }
        assertFalse(p.readInputs(RouteState(far = FarChoice.SINK), ProbeState.NOT_RUN).foreignPlayerSeen)
    }

    @Test fun `with both of VOICE_CALL's channels at zero a declared failure says which term of the shipped clearance failed and that the microphone path was refused`() {
        runs = longArrayOf(0, 0, 25_000, 25_000, 25_000, 0)
        val p = ports(near = 0)
        p.readInputs(RouteState(), ProbeState.NOT_RUN)
        p.declare(RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.PROBE_SILENT), 25_000, 0)
        assertTrue(lines.toString(), lines.any { it.startsWith("mic clearance: shipped cleared=false") })
        assertTrue(lines.toString(), lines.any { it == "mic path: REFUSED_NOT_CLEARED why=PROBE_SILENT" })
        lines.clear()
        runs = longArrayOf(0, 0, 0, 25_000, 25_000, 0)
        val q = ports(near = 0)
        q.readInputs(RouteState(), ProbeState.NOT_RUN)
        q.declare(RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.PROBE_SILENT), 25_000, 0)
        assertTrue("the user's side is there: no microphone line: $lines", lines.none { it.startsWith("mic ") })
    }

    @Test fun `the spans, their verdict and the recorder's lines are told at the end, and the spans are handed to the details file`() {
        val p = ports(near = 0)
        val spans = listOf(SourceSpan(0, 5_000, SideSource.VC_CH0, SideSource.VC_CH1, NearBasis.MAP), SourceSpan(5_000, 9_000, SideSource.VC_CH0, SideSource.SINK, NearBasis.MAP))
        p.logSpans(spans, SegmentVerdict.judge(spans))
        p.publishSources(spans)
        assertEquals(lines.toString(), 2, lines.count { it.startsWith("source span:") })
        assertTrue(lines.toString(), lines.any { it.startsWith("span verdict: OK") })
        assertEquals(1, published.size)
        p.noteGate(com.baba.callvault.services.recording.handoff.GateVerdict.Pass(true))
        assertEquals(CallSwitchLog.GateLabel.PASS, p.gateLabel())
        p.noteGate(com.baba.callvault.services.recording.handoff.GateVerdict.Pending)
        assertEquals("a pending verdict says nothing new", CallSwitchLog.GateLabel.PASS, p.gateLabel())
    }

    // ---- r5 Kotlin M6: a restarted route continues the request numbers ----

    @Test fun `a restarted route continues from the last request number, so the recorder never refuses it as stale`() {
        val first = ports()
        first.readInputs(RouteState(), ProbeState.NOT_RUN); first.probe()
        val last = first.lastSeq
        assertTrue(last >= 2)
        seqs.clear()
        val second = CarrierRoutePorts(
            app = ApplicationProvider.getApplicationContext<Application>(), voipSettingOn = { false }, engineCanSwitch = { true }, callToken = { 0x777L }, showNotice = {},
            sink = {}, clock = { now }, nearChannel = { 1 }, readRuns = { runs }, seqStart = last,
        )
        second.readInputs(RouteState(), ProbeState.NOT_RUN)
        assertEquals(last + 1, seqs.first())
    }

    // ---- r5 Kotlin M4: an ask the recorder never answers is bounded ----

    @Test(timeout = 60_000) fun `an ask that the recorder never answers returns null at the bound instead of waiting for ever`() {
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.recorderApiLevel() } returns 9
        val release = java.util.concurrent.CountDownLatch(1)
        every { svc.switchCallSource(any(), any(), any(), any()) } answers { release.await(30, java.util.concurrent.TimeUnit.SECONDS); reply(SwitchCode.READY, FarSrc.VC_FAR).encode() }
        every { RecorderConnection.service } returns svc
        val p = ports()
        val started = System.nanoTime()
        val result = p.probe() // a probe's own bound is 8 s of the real clock; the hung ask comes back as UNAVAILABLE
        release.countDown()
        assertEquals(ProbeState.UNAVAILABLE, result)
        assertTrue("it came back at about the probe bound, not after the 30 s of the wedge", (System.nanoTime() - started) / 1_000_000 < 15_000)
    }

    @Test(timeout = 60_000) fun `a close is still sent while an earlier check is wedged`() {
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.recorderApiLevel() } returns 9
        val release = java.util.concurrent.CountDownLatch(1); val inCheck = java.util.concurrent.CountDownLatch(1)
        val flagsSeen = java.util.concurrent.CopyOnWriteArrayList<Int>()
        every { svc.switchCallSource(any(), any(), any(), any()) } answers {
            val f = arg<Int>(3); flagsSeen += f
            if (f == flagCheck) { inCheck.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
            reply(SwitchCode.OK, FarSrc.VC_FAR).encode()
        }
        every { RecorderConnection.service } returns svc
        val p = ports()
        val t = Thread { p.readInputs(RouteState(far = FarChoice.SINK), ProbeState.NOT_RUN) }.apply { isDaemon = true; start() }
        assertTrue(inCheck.await(10, java.util.concurrent.TimeUnit.SECONDS))
        p.closeCandidate()
        assertTrue("the close reached the recorder while the check was wedged: $flagsSeen", flagClose in flagsSeen)
        release.countDown(); t.join(10_000)
    }

    @Test fun `with the takeover off a handoff call reads as a route that cannot act, so 2_5_1's own switch stands in, and no segment end is asked`() {
        com.baba.callvault.services.recording.handoff.TakeoverSwitch.forceForTest(null) // the shipped default: OFF
        handoff = true
        val inputs = ports(near = 1).readInputs(RouteState(), ProbeState.NOT_RUN)
        assertEquals(MixAnswer.UNAVAILABLE, inputs.mix)
        assertEquals("2.5.1's Samsung route runs on the first tick, inside its 5 s window", RouteReason.SHIPPED_NEW_ROUTE_REFUSED, ShippedRouteGate.standDownReason(inputs, longArrayOf(-1, -1, 0, 4_000, 4_000, -1)))
        assertTrue("no segment end was asked: $k1Sources", k1Sources.isEmpty())
    }

    @Test fun `with the takeover off a direct call is unchanged and a refused segment end is logged`() {
        com.baba.callvault.services.recording.handoff.TakeoverSwitch.forceForTest(null)
        handoff = false
        assertTrue(ports(near = 1).readInputs(RouteState(), ProbeState.NOT_RUN).mix != MixAnswer.UNAVAILABLE)
        handoff = true; k1Accepts = false
        script = { reply(SwitchCode.REFUSED_NO_COMPOSITE, FarSrc.VC_FAR) }
        ports(near = 1).switchTo(FarChoice.SINK)
        assertTrue(lines.toString(), lines.any { it.contains("takeover not tried: SWITCHED_OFF") })
    }
}
