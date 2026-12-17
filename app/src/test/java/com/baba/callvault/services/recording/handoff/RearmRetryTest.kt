package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.BinderDelivery.HandoffReply
import com.baba.callvault.server.ProofResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RearmRetryTest {
    private val output = ByteArrayOutputStream().apply { write(1) }
    private var opens = 0
    private var live = 0
    private var waits = 0
    private var stopped = false
    private val lines = mutableListOf<String>()

    private fun invalidate(
        proof: ProofResult = ProofResult.Proven, persistent: Boolean = false, released: Boolean = true, hangUp: Boolean = false,
        budget: Int = 1, reply: HandoffReply = HandoffReply.REFUSED,
    ): Boolean {
        val retry = RearmRetry()
        return retry.run(budget, { stopped }, { ms ->
            assertEquals(400L, ms)
            waits++
            stopped = hangUp
            true
        }, { lines += it.render() }) {
            check(live == 0)
            live++
            opens++
            if (opens == 2 && !persistent) {
                output.write(2)
                true
            } else {
                val report = RearmReport()
                retry.rejected(report.token)
                report.previousSession = 1
                report.replacementSession = 2
                report.oldReleased = released
                report.reply = reply
                report.replacementReleased = reply == HandoffReply.REFUSED
                if (report.replacementReleased) live--
                report.finish({ assertEquals(setOf(1, 2), it); proof }) { token, old, clean -> retry.report(token, old, clean) }
                false
            }
        }
    }

    @Test fun m1CleanRefusalContinuesOneOutput() {
        assertTrue(invalidate())
        assertArrayEquals(byteArrayOf(1, 2), output.toByteArray())
        assertEquals(1, live)
        assertEquals(1, waits)
    }

    @Test fun m1PersistentRefusalStopsAfterTwoOpens() {
        assertFalse(invalidate(persistent = true))
        assertEquals(2, opens)
        assertEquals(0, live)
        assertEquals(2, lines.size)
    }

    @Test fun m2UnconfirmedOldReleaseStops() {
        assertFalse(invalidate(released = false))
        assertEquals(1, opens)
        assertTrue(lines.single().contains("old released=false"))
    }

    @Test fun m3HangupDuringPauseCannotReopen() {
        assertFalse(invalidate(hangUp = true))
        assertEquals(1, waits)
        assertEquals(1, opens)
    }

    @Test fun m4BudgetIsShared() {
        assertFalse(invalidate(budget = HandoffEarlyEnd.MAX_REARMS))
        assertEquals(1, opens)
    }

    @Test fun m5UnknownReplyNeverRetries() {
        assertFalse(invalidate(reply = HandoffReply.UNKNOWN))
        assertEquals(1, opens)
        assertEquals(1, live)
        assertTrue(lines.single().contains("UNKNOWN"))
    }

    @Test fun m7UnknownReleaseProofStops() {
        val unknown = ProofResult.Unproven(com.baba.callvault.server.ProofCode.READ_TIMEOUT)
        assertFalse(invalidate(proof = unknown))
        assertEquals(1, opens)
        assertTrue(lines.single().contains("release proven=false"))
    }
}
