package com.baba.callvault.server.encoder

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #432 round 2, B1-4: the stop's interrupt is scheduled, and it only ever reaches the stop it was scheduled for. */
class StopInterruptTest {

    @Test
    fun `a stop still running at its budget is interrupted once, by its scheduled check`() {
        val d = StopDeadline(StopBudget.STOP_AWAIT_MS)
        val gen = d.began(0L)
        var interrupts = 0
        d.fireIfStill(gen, StopBudget.STOP_AWAIT_MS) { interrupts++ }
        d.fireIfStill(gen, StopBudget.STOP_AWAIT_MS + 1) { interrupts++ }
        assertEquals(1, interrupts)
    }

    @Test
    fun `a check scheduled for an earlier stop does nothing to a later one`() {
        val d = StopDeadline(StopBudget.STOP_AWAIT_MS)
        val first = d.began(0L)
        d.ended()
        d.began(1_000L)
        var interrupts = 0
        d.fireIfStill(first, 50_000L) { interrupts++ }
        assertEquals(0, interrupts)
    }

    @Test
    fun `a stop that ended is never interrupted`() {
        val d = StopDeadline(StopBudget.STOP_AWAIT_MS)
        val gen = d.began(0L)
        d.ended()
        var interrupts = 0
        d.fireIfStill(gen, 50_000L) { interrupts++ }
        assertEquals(0, interrupts)
    }
}
