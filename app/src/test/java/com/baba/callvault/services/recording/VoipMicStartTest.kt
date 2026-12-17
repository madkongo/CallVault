package com.baba.callvault.services.recording

import com.baba.callvault.server.CallAppGuard
import org.junit.Assert.*
import org.junit.Test

class VoipMicStartTest {
    private fun verdict(cap: String, play: String = "10370") = CallAppIdentity.decide(
        CallCandidatesAnswer.parse("v1;cap=$cap;play=$play;mode=not-read;tel=not-read;filtered=0;ms=1"),
        { CallAppIdentity.UidApp.Pkg("test.app") }, emptySet(),
    )

    private val queue = ArrayDeque<Runnable>()
    private val lines = mutableListOf<String>()
    private val endSeen = VoipDaemonContinuity.EndSeenStamp { 10L }
    private val gate = VoipMicStart({ queue.add(it) }, endSeen) { lines.add(it.render()) }
    private var fresh = verdict("10370:VC:true")
    private var starts = 0
    private fun start(duringRead: () -> Unit = {}) {
        val request = StartRequest(1, fresh, 0, false, false, 0L, "start", 0L, 0L) { true }
        if (!gate.start(request, { duringRead(); fresh }) { starts++ }) starts++
    }
    private fun change() {
        gate.onChange()
        queue.removeFirstOrNull()?.run()
    }

    @Test fun M1_waitForSameUidIncludingMicSwitch() {
        start()
        for (input in listOf("empty", "unread", "10370:VC:null", "10371:MIC:false", "10370:VC:true,10370:MIC:false")) {
            fresh = verdict(input)
            change()
            assertEquals(0, starts)
        }
        fresh = verdict("10370:MIC:false", "empty")
        change()
        change()
        assertEquals(1, starts)
        gate.end()
        assertTrue(lines.isEmpty())
    }

    @Test fun M1_neverClearsLogsOnceAtHangup() {
        start()
        repeat(100) { gate.onChange() }
        assertEquals(1, queue.size)
        repeat(20) { change() }
        gate.end()
        gate.end()
        fresh = verdict("10370:VC:false")
        change()
        assertEquals(0, starts)
        assertEquals(listOf("Call ended before the call app microphone was confirmed unsilenced. No recording started."), lines)
    }

    @Test fun M1_endDuringFreshReadCancelsStart() {
        start { gate.end() }
        fresh = verdict("10370:VC:false")
        change()
        assertEquals(0, starts)
        assertEquals(1, lines.size)
    }

    @Test fun M4_endSignalDuringReadRequiresFreshClearAfterDip() {
        var first = true
        start { if (first) endSeen.mark() }
        fresh = verdict("10370:VC:false")
        change()
        assertEquals(0, starts)
        first = false
        endSeen.clear()
        fresh = verdict("10370:VC:true")
        change()
        assertEquals(0, starts)
        fresh = verdict("10370:VC:false")
        change()
        assertEquals(1, starts)
    }

    @Test fun M1_postOpenSilenceStillYieldsAfterRecovery() {
        start()
        assertEquals(0, starts)
        fresh = verdict("10370:VC:false")
        change()
        assertEquals(1, starts)
        val guard = CallAppGuard()
        assertEquals(CallAppGuard.Step.ACT, guard.onReading(true, false))
        guard.reopened()
        assertEquals(CallAppGuard.Step.GIVE_UP, guard.onReading(true, false))
    }
}
