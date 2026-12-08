/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #545 S1-M6: the proof read both dumps on every 100 ms pass (about 20 dumps in 1.5 s). With the binder read of the recording monitor, a pass whose
 * binder still lists the session takes no dump; a dump pass follows at most every [ReleaseProof.DUMP_GAP_MS], and one last at the end of the budget. Proven
 * still needs a clean dump pair: the binder alone never proves.
 */
class ReleaseProofCostTest {
    private fun fixture(name: String): String =
        ReleaseProofCostTest::class.java.getResourceAsStream("/release-proof/$name")?.bufferedReader()?.readText() ?: error("missing fixture $name")

    private val policy = fixture("spike-a16-ap-while-new-capture-runs.txt")
    private val flingerBefore = fixture("spike-a16-af-before.txt") // lists session 545
    private val flingerAfter = fixture("spike-a16-af-after.txt")

    private class Clock(var t: Long = 0L) { fun now() = t; fun sleep(ms: Long) { t += ms } }

    private class Run(val result: ProofResult, val dumpPairs: Int, val binderReads: Int)

    private fun run(
        binder: ((Int) -> Boolean?)?,
        flinger: (Int) -> String,
        sessions: Set<Int> = setOf(545),
    ): Run {
        val clock = Clock(); var pairs = 0; var reads = 0
        val result = ReleaseProof.prove(
            sessions, { false }, { policy }, { pairs++; flinger(pairs) }, clock::now, clock::sleep,
            readListed = binder?.let { b -> { reads++; b(reads) } },
        )
        return Run(result, pairs, reads)
    }

    @Test fun `still listed for the whole bound ends STILL_LISTED with at most 2 dump pairs instead of about 15`() {
        val old = run(null, { flingerBefore })
        val new = run({ true }, { flingerBefore })
        assertEquals((old.result as ProofResult.Unproven).why, (new.result as ProofResult.Unproven).why)
        assertEquals(ProofCode.STILL_LISTED, (new.result as ProofResult.Unproven).why)
        assertTrue("old=${old.dumpPairs}", old.dumpPairs >= 10)
        assertTrue("new=${new.dumpPairs}", new.dumpPairs <= 2)
    }

    @Test fun `the input leaves after 0_3 s and the proof is the same Proven with two dump pairs`() {
        // the session leaves the monitor and AudioFlinger together at t=300 ms (pass 4)
        val old = run(null, { n -> if (n < 4) flingerBefore else flingerAfter })
        var passes = 0
        val clock = Clock(); var pairs = 0
        val result = ReleaseProof.prove(
            setOf(545), { false }, { policy }, { pairs++; if (clock.t < 300) flingerBefore else flingerAfter }, clock::now, clock::sleep,
            readListed = { passes++; clock.t < 300 },
        )
        assertEquals(ProofResult.Proven, old.result)
        assertEquals(ProofResult.Proven, result)
        assertTrue("pairs=$pairs", pairs <= 2)
    }

    @Test fun `the monitor says gone but the flinger still lists it, so no proof until a dump says so, at the dump gap pace`() {
        val clock = Clock(); var pairs = 0
        val result = ReleaseProof.prove(
            setOf(545), { false }, { policy }, { pairs++; if (clock.t < 800) flingerBefore else flingerAfter }, clock::now, clock::sleep,
            readListed = { false },
        )
        assertEquals(ProofResult.Proven, result)
        assertTrue("pairs=$pairs", pairs <= 1 + 800 / ReleaseProof.DUMP_GAP_MS + 1)
    }

    @Test fun `the binder alone never proves, even when it says gone for the whole bound`() {
        val r = run({ false }, { flingerBefore })
        assertEquals(ProofCode.STILL_LISTED, (r.result as ProofResult.Unproven).why)
    }

    @Test fun `an unreadable binder is treated as maybe gone, the dump pace applies and the result is the old one`() {
        val old = run(null, { n -> if (n < 4) flingerBefore else flingerAfter })
        val new = run({ null }, { n -> if (n < 2) flingerBefore else flingerAfter })
        assertEquals(old.result, new.result)
        assertEquals(ProofResult.Proven, new.result)
    }

    @Test fun `an unreadable dump is still READ_TIMEOUT and the binder cannot hide it`() {
        val clock = Clock()
        val r = ReleaseProof.prove(setOf(545), { false }, { null }, { flingerAfter }, clock::now, clock::sleep, readListed = { false })
        assertEquals(ProofCode.READ_TIMEOUT, (r as ProofResult.Unproven).why)
    }

    @Test fun `a stop ends it at once without a dump or a binder read`() {
        val clock = Clock(); var reads = 0; var dumps = 0
        ReleaseProof.prove(setOf(545), { true }, { dumps++; policy }, { dumps++; flingerBefore }, clock::now, clock::sleep, readListed = { reads++; true })
        assertEquals(0, dumps); assertEquals(0, reads)
    }
}
