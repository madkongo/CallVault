package com.baba.callvault.server.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The recorder's own word on whether a file was finished (BabApps #432, §2c): the only thing the app may call "finished". */
class FinishLineTest {

    @Test
    fun `a finished file round-trips and is confirmed only with mux ok and EOS ok`() {
        val r = FinishLine.parse(FinishLine.line(7, FinishLine.State.FINALISED, muxOk = true, eosOk = true))!!
        assertEquals(7L, r.id)
        assertTrue(r.confirmed)
        assertFalse(FinishLine.parse(FinishLine.line(7, FinishLine.State.FINALISED, muxOk = true, eosOk = false))!!.confirmed)
        assertFalse(FinishLine.parse(FinishLine.line(7, FinishLine.State.FAILED, muxOk = false, eosOk = true))!!.confirmed)
        assertFalse(FinishLine.parse(FinishLine.line(7, FinishLine.State.UNFINALISED, muxOk = null, eosOk = null))!!.confirmed)
    }

    @Test
    fun `no finish line, an empty answer or garbage reads as no reading, never as finished`() {
        assertNull(FinishLine.parse(null))
        assertNull(FinishLine.parse(""))
        assertNull(FinishLine.parse("capture levels: ch=2 ..."))
        assertNull(FinishLine.parse("finish: id=x state=FINALISED mux=ok eos=ok"))
        assertNull(FinishLine.parse("finish: id=3 state=DONE mux=ok eos=ok"))
    }

    @Test
    fun `the line is found among the other diagnostics lines, and the last one wins`() {
        val text = listOf(
            "route=direct",
            FinishLine.line(1, FinishLine.State.UNFINALISED, null, null),
            "capture levels: ch=2",
            FinishLine.line(1, FinishLine.State.FINALISED, true, true),
        ).joinToString("\n")
        assertTrue(FinishLine.parse(text)!!.confirmed)
    }

    @Test
    fun `a mux stop that was never reached is not ok`() {
        val r = FinishLine.parse("finish: id=2 state=FINALISED mux=none eos=ok")!!
        assertNull(r.muxOk)
        assertFalse(r.confirmed)
    }
}
