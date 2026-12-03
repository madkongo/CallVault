package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 slice (b), design §3.6 (M6): the proof parser against real dumps from the AVD matrix cv-a13 ... cv-a17 (the coordinator's emulator run
 * of 2026-12-03, `reports/g02d2-fixtures`), trimmed to the Inputs section with its surroundings and the session table. Android 11 and 12 print
 * `Inputs dump:` (no count); 13 and later print `Inputs (N):`. Each API has a `held` dump (a capture open: its session is listed), an `after`
 * dump (released: gone) and a `before` dump (nothing open). The OP9 dumps are added to this class the day they are captured.
 */
class ReleaseProofFixturesTest {
    private fun dump(name: String): String? =
        ReleaseProofFixturesTest::class.java.getResourceAsStream("/release-proof/$name")?.bufferedReader()?.readText()

    private class Clock(var t: Long = 0L) { fun now() = t; fun sleep(ms: Long) { t += ms } }

    private fun prove(sessions: Set<Int>, ap: String, af: String): ProofResult {
        val c = Clock()
        return ReleaseProof.prove(sessions, { false }, { ap }, { af }, c::now, c::sleep)
    }

    private val apis = (13..17).toList()

    @Test
    fun `every API's held dump lists the capture's session in the audio policy inputs and in the flinger table`() {
        for (api in apis) {
            val ap = ReleaseProof.parseAudioPolicy(dump("avd-a$api-ap-held.txt")!!)
            assertNotNull("a$api policy", ap)
            assertTrue("a$api structure", ap!!.structureIsPositive)
            assertTrue("a$api sees one input client: ${ap.sessions}", ap.sessions.isNotEmpty())
            val af = ReleaseProof.parseFlingerRefs(dump("avd-a$api-af-held.txt")!!)
            assertNotNull("a$api flinger", af)
            assertTrue("a$api: the held session is in the flinger table too", ap.sessions.any { it in af!! })
        }
    }

    @Test
    fun `every API's held dump is STILL_LISTED and its after dump is PROVEN for the same session`() {
        for (api in apis) {
            val held = ReleaseProof.parseAudioPolicy(dump("avd-a$api-ap-held.txt")!!)!!
            val old = held.sessions
            val heldAf = dump("avd-a$api-af-held.txt")!!
            assertEquals("a$api held", ProofCode.STILL_LISTED, (prove(old, dump("avd-a$api-ap-held.txt")!!, heldAf) as ProofResult.Unproven).why)
            val afterAf = dump("avd-a$api-af-after.txt") ?: continue // cv-a17's after flinger dump was not captured
            assertEquals("a$api after", ProofResult.Proven, prove(old, dump("avd-a$api-ap-after.txt")!!, afterAf))
        }
    }

    @Test
    fun `a dump with nothing open is a positive empty answer on every API`() {
        for (api in apis) {
            val before = ReleaseProof.parseAudioPolicy(dump("avd-a$api-ap-before.txt")!!)
            assertTrue("a$api", before != null && before.structureIsPositive && before.sessions.isEmpty())
        }
    }

    @Test
    fun `Session lines of the output clients, before the Inputs block, are never read as inputs`() {
        // (input session, an output-side session in the same dump), read off the fixtures by hand
        val text = dump("avd-a13-ap-held.txt")!!
        assertTrue(Regex("""Session I[dD]:\s*65\b""").containsMatchIn(text))
        assertEquals(setOf(73), ReleaseProof.parseAudioPolicy(text)!!.sessions)
    }

    @Test
    fun `Android 11 and 12 print another layout, which is UNPARSEABLE - a loud end with a cause, never free`() {
        for (api in listOf(11, 12)) for (kind in listOf("held", "before", "after")) {
            val ap = dump("real-a$api-ap-$kind.txt")!!
            assertTrue("a$api $kind has the old header", ap.contains("Inputs dump:"))
            assertEquals("a$api $kind", null, ReleaseProof.parseAudioPolicy(ap))
            val r = prove(setOf(81), ap, dump("real-a$api-af-$kind.txt")!!)
            assertEquals("a$api $kind", ProofCode.UNPARSEABLE, (r as ProofResult.Unproven).why)
        }
    }
}
