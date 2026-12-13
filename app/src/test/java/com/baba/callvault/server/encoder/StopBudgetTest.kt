package com.baba.callvault.server.encoder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #432, #256: the recorder's stop budget is larger than the waits inside it, and the app's binder wait did not grow. */
class StopBudgetTest {
    @Test fun settleMargin() {
        val joins = StopBudget.READ_JOIN_MS + StopBudget.READ_SETTLE_JOIN_MS + StopBudget.ENCODE_JOIN_MS
        assertTrue(StopBudget.STOP_AWAIT_MS >= joins + StopBudget.EOS_DRAIN_MS + 1000L)
    }


    @Test
    fun `the stop deadline is longer than the session's own joins plus the EOS drain`() {
        assertTrue(StopBudget.STOP_AWAIT_MS > StopBudget.READ_JOIN_MS + StopBudget.ENCODE_JOIN_MS + StopBudget.EOS_DRAIN_MS)
    }

    @Test
    fun `the binder reply the app waits for on its main thread is still at most 6 s`() {
        assertTrue(StopBudget.REPLY_WAIT_MS <= 6_000L)
        assertTrue(StopBudget.REPLY_WAIT_MS < StopBudget.STOP_AWAIT_MS)
    }

    @Test
    fun `the EOS drain bound in the pump is the one in the budget`() {
        assertTrue(EncoderPump.EOS_DRAIN_MS == StopBudget.EOS_DRAIN_MS)
    }

    @Test
    fun `a stop is overdue only past the deadline, once, and never after it ended`() {
        val d = StopDeadline(StopBudget.STOP_AWAIT_MS)
        assertFalse(d.overdue(0L))
        d.began(1_000L)
        assertFalse(d.overdue(1_000L + StopBudget.STOP_AWAIT_MS - 1))
        assertTrue(d.overdue(1_000L + StopBudget.STOP_AWAIT_MS))
        assertFalse("said once", d.overdue(1_000L + StopBudget.STOP_AWAIT_MS + 5))
        d.began(50_000L)
        d.ended()
        assertFalse(d.overdue(50_000L + StopBudget.STOP_AWAIT_MS * 2))
    }
}
