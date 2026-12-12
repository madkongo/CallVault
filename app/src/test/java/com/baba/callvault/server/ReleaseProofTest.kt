package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 slice (b), design §3.6 (M6): the release proof's parser and runner. The fixtures are real dumps from the emulator spike of
 * 2026-12-03 (cv-a16): `avd-a16-*`. Session 545 is the old input (released), 553 the new capture that was running in the policy dump.
 */
class ReleaseProofTest {
    private fun fixture(name: String): String =
        ReleaseProofTest::class.java.getResourceAsStream("/release-proof/$name")?.bufferedReader()?.readText() ?: error("missing fixture $name")

    private val policyNewCaptureRuns = fixture("spike-a16-ap-while-new-capture-runs.txt")
    private val flingerBefore = fixture("spike-a16-af-before.txt")
    private val flingerAfter = fixture("spike-a16-af-after.txt")
    private val flingerAfterProxyKept = fixture("spike-a16-af-after-proxy-kept.txt")

    @Test
    fun `the policy block is read as declared 1, found 1, with the new capture's session`() {
        val p = ReleaseProof.parseAudioPolicy(policyNewCaptureRuns)!!
        assertEquals(1, p.declared); assertEquals(1, p.descriptors)
        assertTrue(p.structureIsPositive)
        assertEquals(setOf(553), p.sessions)
    }

    @Test
    fun `Session ID lines under Outputs are never read (201 and 513 are output clients)`() {
        val p = ReleaseProof.parseAudioPolicy(policyNewCaptureRuns)!!
        assertTrue(201 !in p.sessions && 513 !in p.sessions)
    }

    @Test
    fun `the flinger table gives the first-column ids, before and after the release`() {
        assertEquals(setOf(201, 513, 545), ReleaseProof.parseFlingerRefs(flingerBefore))
        assertEquals(setOf(201, 513), ReleaseProof.parseFlingerRefs(flingerAfter))
        // The control run with the extracted proxy still referenced (h-1): the old input, session 265, is gone anyway; 273 is the new capture.
        assertEquals(setOf(201, 241, 233, 249, 273), ReleaseProof.parseFlingerRefs(flingerAfterProxyKept))
    }

    @Test
    fun `a missing header or column line is unparseable, and a declared count that does not match the descriptors is not positive`() {
        assertNull(ReleaseProof.parseAudioPolicy("nothing here\n Outputs (1):\n"))
        assertNull(ReleaseProof.parseFlingerRefs("Global session refs:\n  something else\n"))
        assertNull(ReleaseProof.parseFlingerRefs("no table at all"))
        val mismatch = " Inputs (2):\n  1. Port ID: 5; x\n     AudioRecord Clients (1):\n      1. Port ID: 6; Session ID: 9; uid 1\n\n Total Effects\n"
        val p = ReleaseProof.parseAudioPolicy(mismatch)!!
        assertEquals(2, p.declared); assertEquals(1, p.descriptors)
        assertTrue(!p.structureIsPositive)
    }

    @Test
    fun `an Inputs (0) block with no descriptors is a positive empty answer`() {
        val p = ReleaseProof.parseAudioPolicy(" Inputs (0):\n\n Total Effects CPU: 0\n")!!
        assertTrue(p.structureIsPositive); assertTrue(p.sessions.isEmpty())
    }

    @Test
    fun `the block ends at the next section, so a later Session ID is not an input's`() {
        val dump = " Inputs (1):\n  1. Port ID: 1; x\n     AudioRecord Clients (1):\n      1. Port ID: 2; Session ID: 7; uid 1\n\n Audio sources (1):\n  1. Port ID: 3; Session ID: 99; uid 1\n"
        assertEquals(setOf(7), ReleaseProof.parseAudioPolicy(dump)!!.sessions)
    }

    private class Clock(var t: Long = 0L) { fun now() = t; fun sleep(ms: Long) { t += ms } }

    private fun prove(sessions: Set<Int>, ap: () -> String?, af: () -> String?, stop: () -> Boolean = { false }, clock: Clock = Clock()) =
        ReleaseProof.prove(sessions, stop, ap, af, clock::now, clock::sleep)

    @Test
    fun `proven when both dumps are positive and the old session is in neither`() {
        assertEquals(ProofResult.Proven, prove(setOf(545), { policyNewCaptureRuns }, { flingerAfter }))
    }

    @Test
    fun `the proxy-kept control run proves the old input (265) gone as well`() {
        assertEquals(ProofResult.Proven, prove(setOf(265), { policyNewCaptureRuns }, { flingerAfterProxyKept }))
    }

    @Test
    fun `still listed in the flinger table, for the whole bound, is STILL_LISTED after about 1_5 s of passes`() {
        val clock = Clock(); var passes = 0
        val r = prove(setOf(545), { policyNewCaptureRuns }, { passes++; flingerBefore }, clock = clock)
        assertEquals(ProofCode.STILL_LISTED, (r as ProofResult.Unproven).why)
        assertTrue("passes=$passes", passes in 10..16)
        assertTrue(clock.t in 1_400L..1_600L)
    }

    @Test
    fun `still listed in the policy inputs is STILL_LISTED (the new capture's own session is the example)`() {
        assertEquals(ProofCode.STILL_LISTED, ((prove(setOf(553), { policyNewCaptureRuns }, { flingerAfter })) as ProofResult.Unproven).why)
    }

    @Test
    fun `it turns proven when the input leaves between two passes`() {
        var n = 0
        val r = prove(setOf(545), { policyNewCaptureRuns }, { if (n++ < 3) flingerBefore else flingerAfter })
        assertEquals(ProofResult.Proven, r)
        assertEquals(4, n)
    }

    @Test
    fun `an unreadable dump is READ_TIMEOUT and an unparseable one is UNPARSEABLE, never proven`() {
        assertEquals(ProofCode.READ_TIMEOUT, (prove(setOf(545), { null }, { flingerAfter }) as ProofResult.Unproven).why)
        assertEquals(ProofCode.READ_TIMEOUT, (prove(setOf(545), { policyNewCaptureRuns }, { null }) as ProofResult.Unproven).why)
        assertEquals(ProofCode.UNPARSEABLE, (prove(setOf(545), { "garbage" }, { flingerAfter }) as ProofResult.Unproven).why)
        assertEquals(ProofCode.UNPARSEABLE, (prove(setOf(545), { policyNewCaptureRuns }, { "garbage" }) as ProofResult.Unproven).why)
    }

    @Test
    fun `with no session ids to look for nothing can be proven`() {
        assertEquals(ProofCode.UNPARSEABLE, (prove(emptySet(), { policyNewCaptureRuns }, { flingerAfter }) as ProofResult.Unproven).why)
    }

    @Test
    fun `a stop ends the proof at once without another read`() {
        var reads = 0
        val r = prove(setOf(545), { reads++; policyNewCaptureRuns }, { flingerBefore }, stop = { true })
        assertNotNull(r as? ProofResult.Unproven)
        assertEquals(0, reads)
    }

    @Test
    fun `several session ids are all checked, a re-arm's included`() {
        assertEquals(ProofCode.STILL_LISTED, (prove(setOf(545, 513), { policyNewCaptureRuns }, { flingerAfter }) as ProofResult.Unproven).why)
        assertEquals(ProofResult.Proven, prove(setOf(545, 546), { policyNewCaptureRuns }, { flingerAfter }))
    }
}
