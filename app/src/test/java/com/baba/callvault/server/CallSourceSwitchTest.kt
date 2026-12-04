/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (BabApps #393) slice (a): the recorder's gate, the seq replay rule and the generation check, through the real [CallSourceSwitch]. */
class CallSourceSwitchTest {

    private class Deps : SwitchDeps {
        var clock = 0L
        var gen: Long? = 1L
        var other = false
        var mix = MixState.READY
        var cleared = false
        override fun nowMs() = clock
        override fun callGeneration(callToken: Long): Long? = if (callToken == TOKEN) gen else null
        override fun otherCaptureRunning() = other
        override fun mixState() = mix
        override fun micNearCleared() = cleared
    }

    private class Composite(val deps: Deps) : CompositePort {
        val calls = mutableListOf<String>()
        var far = FarSrc.VC_FAR
        var near = NearSrc.VC
        var selectCostMs = 0L
        var bumpGen = false
        override fun far() = far
        override fun near() = near
        override fun openCandidate(uids: CarrierUidSet?, gen: Long): SwitchCode { calls += "open"; return SwitchCode.OK }
        override fun closeCandidate() { calls += "close"; far = FarSrc.VC_FAR }
        override fun select(far: FarSrc, gen: Long): SwitchCode {
            calls += "select:${far.name}"
            deps.clock += selectCostMs
            if (bumpGen) deps.gen = 2L
            this.far = far
            return SwitchCode.OK
        }
        override fun selectMic(gen: Long): SwitchCode { calls += "mic"; near = NearSrc.MIC; return SwitchCode.OK }
    }

    private class Probe(var answer: ProbeAnswer = ProbeAnswer(SwitchCode.HEARD, "00ff")) : ProbePort {
        var runs = 0
        override fun probe(uids: CarrierUidSet?, stop: () -> Boolean): ProbeAnswer { runs++; return answer }
    }

    private val deps = Deps()
    private val composite = Composite(deps)
    private val probe = Probe()
    private var enabled = true
    private fun sw(c: CompositePort? = composite) = CallSourceSwitch(deps, { enabled }, c, probe)
    private var seq = 0
    private fun call(s: CallSourceSwitch, target: String, flags: Int, token: Long = TOKEN, q: Int = ++seq) = s.switchCallSource(target, token, q, flags)

    @Test fun `a build with the feature off refuses everything and touches nothing`() {
        enabled = false
        val s = sw()
        for (f in listOf(0, F_CHECK, F_PROBE, F_OPEN, F_CLOSE)) {
            assertEquals(SwitchCode.REFUSED_DISABLED, call(s, "SINK", f).code)
        }
        assertTrue(composite.calls.isEmpty()); assertEquals(0, probe.runs)
    }

    @Test fun `two flags at once, an unknown target or a null target are bad arguments`() {
        val s = sw()
        assertEquals(SwitchCode.REFUSED_BAD_ARGS, call(s, "SINK", F_CHECK or F_PROBE).code)
        assertEquals(SwitchCode.REFUSED_BAD_ARGS, call(s, "ELSEWHERE", 0).code)
        assertEquals(SwitchCode.REFUSED_BAD_ARGS, s.switchCallSource(null, TOKEN, 9, 0).code)
        assertEquals(SwitchCode.REFUSED_BAD_ARGS, call(s, "SINK", 99).code)
        assertTrue(composite.calls.isEmpty())
    }

    @Test fun `token 0 and a token with no open call are refused before anything runs`() {
        val s = sw()
        assertEquals(SwitchCode.REFUSED_NO_TOKEN, call(s, "SINK", 0, token = 0L).code)
        assertEquals(SwitchCode.REFUSED_STALE_CALL, call(s, "SINK", 0, token = 77L).code)
        assertTrue(composite.calls.isEmpty())
    }

    @Test fun `a repeated or older seq is refused and the action is not repeated`() {
        val s = sw()
        assertEquals(SwitchCode.OK, call(s, "SINK", 0, q = 5).code)
        assertEquals(SwitchCode.REFUSED_STALE_SEQ, call(s, "SINK", 0, q = 5).code)
        assertEquals(SwitchCode.REFUSED_STALE_SEQ, call(s, "VC_FAR", 0, q = 4).code)
        assertEquals(listOf("select:SINK"), composite.calls)
        assertEquals(SwitchCode.OK, call(s, "VC_FAR", 0, q = 6).code)
    }

    @Test fun `a new call token restarts the seq count`() {
        val s = sw()
        assertEquals(SwitchCode.OK, call(s, "SINK", 0, q = 50).code)
        deps.gen = 1L
        // another call: the same slot of the Deps answers only TOKEN, so the second token is simulated as a stale one
        assertEquals(SwitchCode.REFUSED_STALE_CALL, call(s, "SINK", 0, token = TOKEN + 1, q = 1).code)
    }

    @Test fun `every reply carries far near and seq`() {
        val s = sw()
        val r = call(s, "SINK", F_CHECK, q = 3)
        val parsed = SwitchReply.parse(r.encode())!!
        assertEquals(3, parsed.seq); assertEquals(FarSrc.VC_FAR, parsed.far); assertEquals(NearSrc.VC, parsed.near)
        assertTrue(r.encode().startsWith("v1;"))
        val refused = call(sw(), "SINK", 0, token = 0L, q = 4)
        assertTrue(SwitchReply.parse(refused.encode())!!.seq == 4)
    }

    @Test fun `a reply that does not parse is null`() {
        assertNull(SwitchReply.parse(null)); assertNull(SwitchReply.parse("")); assertNull(SwitchReply.parse("v2;code=OK"))
        assertNull(SwitchReply.parse("v1;code=NOPE;far=SINK;near=VC;seq=1"))
    }

    @Test fun `CHECK answers the mix state and touches no composite or probe`() {
        val s = sw()
        assertEquals(SwitchCode.READY, call(s, "SINK", F_CHECK).code)
        deps.mix = MixState.NOT_ARMED; assertEquals(SwitchCode.MIX_NOT_ARMED, call(s, "SINK", F_CHECK).code)
        deps.mix = MixState.TOO_LATE; assertEquals(SwitchCode.MIX_TOO_LATE, call(s, "SINK", F_CHECK).code)
        deps.mix = MixState.UNAVAILABLE; assertEquals(SwitchCode.MIX_UNAVAILABLE, call(s, "SINK", F_CHECK).code)
        deps.mix = MixState.READY; deps.other = true
        assertEquals("another capture running is not ready", SwitchCode.REFUSED_OTHER_CAPTURE, call(s, "SINK", F_CHECK).code)
        assertTrue(composite.calls.isEmpty()); assertEquals(0, probe.runs)
    }

    @Test fun `a probe needs a ready mix and no other capture, and runs one at a time`() {
        val s = sw()
        deps.mix = MixState.NOT_ARMED
        assertEquals(SwitchCode.MIX_NOT_ARMED, call(s, "SINK", F_PROBE).code)
        deps.mix = MixState.READY; deps.other = true
        assertEquals(SwitchCode.REFUSED_OTHER_CAPTURE, call(s, "SINK", F_PROBE).code)
        assertEquals(0, probe.runs)
        deps.other = false
        val r = call(s, "SINK;uids=1000,1001;ims=1", F_PROBE)
        assertEquals(SwitchCode.HEARD, r.code); assertEquals("00ff", r.detail); assertEquals(1, probe.runs)
    }

    @Test fun `a second probe while one runs answers BUSY`() {
        lateinit var s: CallSourceSwitch
        var inner: SwitchReply? = null
        val busyProbe = object : ProbePort {
            override fun probe(uids: CarrierUidSet?, stop: () -> Boolean): ProbeAnswer {
                inner = call(s, "SINK", F_PROBE)
                return ProbeAnswer(SwitchCode.SILENT, "")
            }
        }
        s = CallSourceSwitch(deps, { true }, composite, busyProbe)
        assertEquals(SwitchCode.SILENT, call(s, "SINK", F_PROBE).code)
        assertEquals(SwitchCode.BUSY, inner!!.code)
    }

    @Test fun `PROBE_CANCEL stops a running probe`() {
        lateinit var s: CallSourceSwitch
        var stoppedSeen = false
        val p = object : ProbePort {
            override fun probe(uids: CarrierUidSet?, stop: () -> Boolean): ProbeAnswer {
                call(s, "SINK", F_PROBE_CANCEL)
                stoppedSeen = stop()
                return ProbeAnswer(SwitchCode.UNAVAILABLE, "")
            }
        }
        s = CallSourceSwitch(deps, { true }, composite, p)
        call(s, "SINK", F_PROBE)
        assertTrue(stoppedSeen)
    }

    @Test fun `without a composite a candidate open and a switch answer NO_COMPOSITE and a close is still OK`() {
        val s = sw(null)
        assertEquals(SwitchCode.REFUSED_NO_COMPOSITE, call(s, "SINK", F_OPEN).code)
        assertEquals(SwitchCode.REFUSED_NO_COMPOSITE, call(s, "SINK", 0).code)
        assertEquals(SwitchCode.OK, call(s, "SINK", F_CLOSE).code)
    }

    @Test fun `a far switch selects once and never opens a microphone`() {
        val s = sw()
        val r = call(s, "SINK", 0)
        assertEquals(SwitchCode.OK, r.code); assertEquals(FarSrc.SINK, r.far)
        assertEquals(listOf("select:SINK"), composite.calls)
        assertFalse(composite.calls.contains("mic"))
    }

    @Test fun `a far switch past 1500 ms is refused as a timeout and the sink is closed`() {
        composite.selectCostMs = 1_600L
        val r = call(sw(), "SINK", 0)
        assertEquals(SwitchCode.REFUSED_TIMEOUT, r.code)
        assertEquals(listOf("select:SINK", "close"), composite.calls)
        assertEquals("the selector is back on the voice call's own far side", FarSrc.VC_FAR, r.far)
    }

    @Test fun `a switch that finds its call generation changed is refused as stopped and the sink is closed`() {
        composite.bumpGen = true
        val r = call(sw(), "SINK", 0)
        assertEquals(SwitchCode.REFUSED_STOPPED, r.code)
        assertEquals(listOf("select:SINK", "close"), composite.calls)
    }

    @Test fun `a switch needs the mix ready and no other capture`() {
        val s = sw()
        deps.mix = MixState.TOO_LATE
        assertEquals(SwitchCode.MIX_TOO_LATE, call(s, "SINK", 0).code)
        deps.mix = MixState.READY; deps.other = true
        assertEquals(SwitchCode.REFUSED_OTHER_CAPTURE, call(s, "SINK", 0).code)
        assertTrue(composite.calls.isEmpty())
    }

    @Test fun `going back to the voice call far side needs no mix at all`() {
        deps.mix = MixState.NOT_ARMED
        val r = call(sw(), "VC_FAR", 0)
        assertEquals(SwitchCode.OK, r.code)
        assertEquals(listOf("select:VC_FAR"), composite.calls)
    }

    @Test fun `MIC_NEAR on a build that is not cleared opens no microphone`() {
        deps.cleared = false
        val r = call(sw(), "MIC_NEAR", 0)
        assertEquals(SwitchCode.REFUSED_NOT_CLEARED, r.code)
        assertFalse(composite.calls.contains("mic"))
    }

    @Test fun `MIC_NEAR on a cleared build reaches the composite once`() {
        deps.cleared = true
        val r = call(sw(), "MIC_NEAR", 0)
        assertEquals(SwitchCode.OK, r.code); assertEquals(NearSrc.MIC, r.near)
        assertEquals(listOf("mic"), composite.calls)
    }

    @Test fun `a candidate open carries the decoded uid set`() {
        var seen: CarrierUidSet? = null
        val c = object : CompositePort by composite {
            override fun openCandidate(uids: CarrierUidSet?, gen: Long): SwitchCode { seen = uids; return SwitchCode.OK }
        }
        call(sw(c), "SINK;uids=1000,1001,10123;ims=1", F_OPEN)
        assertEquals(setOf(1000, 1001, 10123), seen!!.uids); assertTrue(seen!!.imsFound)
    }

    companion object {
        const val TOKEN = 42L
        const val F_CHECK = 1; const val F_PROBE = 2; const val F_PROBE_CANCEL = 4; const val F_OPEN = 8; const val F_CLOSE = 16
    }

    // ---- r5 Kotlin M2: a close and a cancel are always accepted ----

    @Test fun `a close is OK and runs even with token 0, a stale call or a stale seq, and so is a cancel`() {
        val s = sw()
        deps.gen = null
        for ((token, q) in listOf(0L to 5, 99L to 6, TOKEN to 7)) {
            composite.calls.clear()
            assertEquals(SwitchCode.OK, s.switchCallSource("VC_FAR", token, q, F_CLOSE).code)
            assertEquals("the sink was closed for token $token: ${composite.calls}", listOf("close"), composite.calls)
        }
        assertEquals("a repeated seq", SwitchCode.OK, s.switchCallSource("VC_FAR", TOKEN, 7, F_CLOSE).code)
        assertEquals(SwitchCode.OK, s.switchCallSource(null, 0L, 1, 4).code) // PROBE_CANCEL
    }

    @Test fun `a switch with token 0 or a stale call is still refused`() {
        val s = sw()
        assertEquals(SwitchCode.REFUSED_NO_TOKEN, s.switchCallSource("SINK", 0L, 20, 0).code)
        deps.gen = null
        assertEquals(SwitchCode.REFUSED_STALE_CALL, s.switchCallSource("SINK", TOKEN, 21, 0).code)
    }
}
