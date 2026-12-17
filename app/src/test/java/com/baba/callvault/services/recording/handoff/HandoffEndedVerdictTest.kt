package com.baba.callvault.services.recording.handoff

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.services.recording.MixResult
import org.junit.Assert.assertEquals
import org.junit.Test

class HandoffEndedVerdictTest {
    @Test fun m6HandoffLossIsDistinctFromDeath() {
        val call = MixResult(false, null, daemonLoss = true, handoffEnded = true,
            finish = com.baba.callvault.services.recording.verdict.FinishState.FINALISED)
        assertEquals(CallOutcome.Failed(FailureReason.HANDOFF_ENDED), call.verdict(500_000))
        assertEquals(CallOutcome.Failed(FailureReason.DAEMON_DIED), call.copy(handoffEnded = false).verdict(500_000))
    }
}
