package com.baba.callvault.server.echo

import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class SafeFarAlignerTest {

    @Test
    fun `a wrong-sized chunk falls back to the raw far side for the rest of the call`() {
        val logs = mutableListOf<String>()
        val safe = SafeFarAligner(EchoAligner.CHUNK_FRAMES * 2) { logs += it.render() }
        val tooShort = ByteArray(10)
        assertSame(tooShort, safe.align(tooShort, tooShort))
        val ok = ByteArray(EchoAligner.CHUNK_FRAMES * 2)
        assertSame(ok, safe.align(ok, ok))
        assertTrue(logs.single().contains("aligner failed"))
    }

    /** Runs [seconds] of far noise, with the near side holding it [leakMs] late or not at all. */
    private fun linesOfCall(seconds: Int, leakMs: Int?): List<String> {
        val logs = mutableListOf<String>()
        val safe = SafeFarAligner(EchoAligner.CHUNK_FRAMES * 2, EchoAligner { it.run() }) { logs += it.render() }
        val rnd = Random(11)
        val far = ShortArray(seconds * EchoAligner.SAMPLE_RATE) { (rnd.nextDouble(-1.0, 1.0) * 6000).toInt().toShort() }
        val near = ShortArray(far.size) { i ->
            val leak = leakMs?.let { far.getOrNull(i - it * EchoAligner.SAMPLE_RATE / 1000) } ?: 0
            (leak + rnd.nextDouble(-1.0, 1.0) * 2000).toInt().toShort()
        }
        for (from in 0..far.size - EchoAligner.CHUNK_FRAMES step EchoAligner.CHUNK_FRAMES) {
            safe.align(chunk(near, from), chunk(far, from))
        }
        return logs
    }

    private fun chunk(s: ShortArray, from: Int) = ByteArray(EchoAligner.CHUNK_FRAMES * 2) { b ->
        (s[from + b / 2].toInt() shr (8 * (b % 2))).toByte()
    }

    @Test
    fun `a call with no late copy says so once`() {
        val line = linesOfCall(seconds = 130, leakMs = null).single()
        assertTrue(line, line.startsWith("VoIP echo: no late far voice settled after 60 searches"))
    }

    @Test
    fun `a call whose copy was found never says it was not`() {
        val line = linesOfCall(seconds = 80, leakMs = 75).single()
        assertTrue(line, line.startsWith("VoIP echo: far voice found in the mic 75"))
    }

    @Test
    fun `after a failure nobody knows whether there was a late copy`() {
        val chunk = ByteArray(AppCallRig.CHUNK * 2)
        val fine = SafeFarAligner(chunk.size, EchoAligner { it.run() }) {}
        fine.align(chunk, chunk)
        assertEquals("no late copy was found", 0, fine.settledAtEnd())

        val broken = SafeFarAligner(chunk.size, EchoAligner { throw IllegalStateException("x") }) {}
        val far = AppCallRig.farVoice(4, isPausing = false)
        for (at in 0 until far.size step AppCallRig.CHUNK) broken.align(AppCallRig.bytes(far, at), AppCallRig.bytes(far, at))
        assertNull(broken.settledAtEnd())
    }
}
