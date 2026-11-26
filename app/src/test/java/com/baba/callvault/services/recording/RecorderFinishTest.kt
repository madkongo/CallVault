package com.baba.callvault.services.recording

import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #432 (brief correction 3): the app calls a recorder file finished only on the recorder's own finish line with
 * mux=ok. An older recorder with no line is UNKNOWN; a file that merely opens after the late wait is still UNFINALISED.
 */
class RecorderFinishTest {

    private fun line(state: FinishLine.State, mux: Boolean?, eos: Boolean?, id: Long = 4) =
        "route=direct\n" + FinishLine.line(id, state, mux, eos)

    @Test
    fun `an older recorder with no finish line is UNKNOWN and is not waited for`() {
        val r = RecorderFinish.atRelease("route=direct\ncapture levels: ch=2")
        assertEquals(FinishState.UNKNOWN, r.state)
        assertFalse(r.waitLate)
        assertEquals(FinishState.UNKNOWN, RecorderFinish.atRelease(null).state)
        assertEquals(FinishState.UNKNOWN, RecorderFinish.atRelease("").state)
    }

    @Test
    fun `only a confirmed finish is FINALISED`() {
        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(line(FinishLine.State.FINALISED, true, true)).state)
        val noEos = RecorderFinish.atRelease(line(FinishLine.State.FINALISED, true, false))
        assertEquals(FinishState.UNFINALISED, noEos.state)
        assertFalse("the encoder is done; there is nothing to wait for", noEos.waitLate)
    }

    @Test
    fun `a file still being finished waits in the background, and a failed mux stop is probed there`() {
        val pending = RecorderFinish.atRelease(line(FinishLine.State.UNFINALISED, null, null))
        assertEquals(FinishState.UNFINALISED, pending.state)
        assertTrue(pending.waitLate)
        assertEquals(4L, pending.id)
        val failed = RecorderFinish.atRelease(line(FinishLine.State.FAILED, false, true))
        assertEquals(FinishState.UNFINALISED, failed.state)
        assertTrue(failed.waitLate)
    }

    @Test
    fun `after the late wait, a confirmed line of the same session is FINALISED`() {
        assertEquals(FinishState.FINALISED, RecorderFinish.afterLate(line(FinishLine.State.FINALISED, true, true), 4L) { false })
    }

    @Test
    fun `after the late wait, a line of another session or none at all is not a finish, and the probe decides between UNFINALISED and raw kept`() {
        assertEquals(FinishState.UNFINALISED, RecorderFinish.afterLate(line(FinishLine.State.FINALISED, true, true, id = 5), 4L) { true })
        assertEquals(FinishState.FAILED_RAW_KEPT, RecorderFinish.afterLate(null, 4L) { false })
        assertEquals("a file that merely opens is never FINALISED", FinishState.UNFINALISED,
            RecorderFinish.afterLate(line(FinishLine.State.UNFINALISED, null, null), 4L) { true })
        assertEquals(FinishState.FAILED_RAW_KEPT, RecorderFinish.afterLate(line(FinishLine.State.FAILED, false, true), 4L) { false })
    }

    @Test
    fun `the late poll stops as soon as the session's line is no longer UNFINALISED`() {
        assertFalse(RecorderFinish.stillFinishing(line(FinishLine.State.FINALISED, true, true), 4L))
        assertTrue(RecorderFinish.stillFinishing(line(FinishLine.State.UNFINALISED, null, null), 4L))
        assertTrue("a missing line keeps waiting until the bound", RecorderFinish.stillFinishing(null, 4L))
    }
}
