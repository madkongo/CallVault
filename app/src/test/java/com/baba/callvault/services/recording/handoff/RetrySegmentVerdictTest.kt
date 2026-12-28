package com.baba.callvault.services.recording.handoff

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailedCallWording
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.services.recording.MixResult
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.R
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RetrySegmentVerdictTest {
    private val connected = Connection.Yes(0L)
    private val call = MixResult(false, null, connection = connected, finish = FinishState.FINALISED)

    private fun record(missing: Int, retry: Boolean = true, late: Boolean = false): CallOutcome {
        val meter = CaptureLevelMeter(2, 16000)
        val segments = RetrySegments(16000, 2)
        fun feed(frames: Int, silent: Int): Long {
            val bytes = ByteArray(frames * 4) { if (it % 2 == 1 && it % 4 / 2 != silent) 32 else 0 }
            meter.accept(bytes, bytes.size)
            return bytes.size.toLong()
        }
        val before = feed(160001, -1)
        val attempt = RearmRetry()
        var asks = 0
        assertTrue(attempt.run(1, { false }, { true }, {}) {
            if (retry && ++asks == 1) {
                val token = android.os.Binder()
                attempt.rejected(token)
                attempt.report(token, true, true)
                false
            } else true
        })
        segments.next(before, attempt.retried)
        segments.next(feed(160000, missing), false)
        feed(160000, -1)
        val levels = segments.attach(meter.levels())
        val result = if (late) call.resolvedAfterRelease(FinishState.FINALISED, connected, levels) else call.copy(levels = levels)
        return result.verdict(500_000)
    }

    @Test fun m1EarlierSpeechCannotCoverEitherLostVoice() {
        for (side in 0..1) for (late in listOf(false, true)) {
            assertEquals(CallOutcome.Failed(FailureReason.ONE_SIDE_LOST), record(side, late = late))
        }
        assertEquals(CallOutcome.Verified, record(-1, retry = false))
    }

    @Test fun m2RecoveredGapIsNotContinuous() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED), record(-1))
    }

    @Test fun m3OnlyFinalisedPrefixGetsSavedWording() {
        val ended = call.copy(handoffEnded = true)
        assertEquals(CallOutcome.Failed(FailureReason.EMPTY_FILE), ended.verdict(0L))
        for (finish in FinishState.entries.filter { it != FinishState.FINALISED }) {
            assertEquals(CallOutcome.Failed(FailureReason.HANDOFF_UNFINISHED), ended.copy(finish = finish).verdict(500_000))
        }
        assertEquals(CallOutcome.Failed(FailureReason.HANDOFF_ENDED), ended.verdict(500_000))
        assertEquals(R.string.home_health_handoff_at, FailedCallWording.stringRes(FailureReason.HANDOFF_ENDED, true))
        assertEquals(R.string.home_health_handoff, FailedCallWording.stringRes(FailureReason.HANDOFF_ENDED, false))
    }
}
