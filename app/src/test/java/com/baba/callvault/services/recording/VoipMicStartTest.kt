package com.baba.callvault.services.recording

import com.baba.callvault.server.CallAppGuard
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class VoipMicStartTest {
    private fun verdict(cap: String, play: String = "10370", pkg: String? = "test.app") = CallAppIdentity.decide(
        CallCandidatesAnswer.parse("v1;cap=$cap;play=$play;mode=not-read;tel=not-read;filtered=0;ms=1"),
        { if (pkg == null) CallAppIdentity.UidApp.Unknown else CallAppIdentity.UidApp.Pkg(pkg) }, emptySet(),
    )

    private val queue = ArrayDeque<Runnable>()
    private val lines = mutableListOf<String>()
    private val endSeen = VoipDaemonContinuity.EndSeenStamp { 10L }
    @get:Rule val phone = TemporaryFolder()
    private fun episode() = VoipMicStart({ queue.add(it) }, endSeen, { phone.root }) { lines.add(it.render()) }
    private var gate = episode()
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

    @Test fun M9_manualTapRefreshesCachedSilenceBeforeLearning() {
        val cache = CallIdentityCache({ 0L })
        cache.put(1, fresh)
        fresh = cache.forRecordTap(1, CallAppIdentity.UNKNOWN_VERDICT) { verdict("10370:VC:false") }
        assertNull(fresh.silencedApp)
        start()
        assertEquals(1, starts)
        assertTrue(lines.isEmpty())
    }

    @Test fun M6_learnPerPackageOnlyOnFreshSilence() {
        start()
        start()
        repeat(10) { change() }
        assertEquals(0, starts)
        assertTrue(lines.single().contains("learned"))
        gate.end()
        gate = episode()
        fresh = verdict("10370:VC:false")
        start()
        assertEquals(1, starts)
        assertEquals(2, lines.size)
        fresh = verdict("10370:VC:true")
        start()
        assertTrue(lines.last().contains("known"))
        gate.end()
        gate = episode()
        fresh = verdict("10370:VC:true", pkg = "second.app")
        start()
        assertTrue(lines.last().contains("learned"))
        assertEquals(2, phone.root.listFiles()!!.size)
        assertEquals(3, lines.count { it.startsWith("QUIRK") })
    }

    @Test fun M7_packageMustMatchEvenIfUidIsReused() {
        fresh = verdict("10370:VC:true", pkg = null)
        start()
        fresh = verdict("10370:VC:true", play = "10371")
        start()
        fresh = verdict("10370:VC:false,10371:MIC:true")
        start()
        assertEquals(3, starts)
        assertTrue(lines.isEmpty())
        fresh = verdict("10370:VC:true")
        start()
        fresh = verdict("10370:VC:false", pkg = "second.app")
        change()
        assertEquals(3, starts)
        assertTrue(lines.single().startsWith("QUIRK"))
    }

    @Test fun M8_unwritableMarkerStillProtectsCall() {
        val file = phone.newFile()
        gate = VoipMicStart({ queue.add(it) }, endSeen, { file }) { lines.add(it.render()) }
        start()
        repeat(5) { change() }
        assertEquals(0, starts)
        assertTrue(lines.single().contains("storage unavailable"))
        fresh = verdict("10370:MIC:false")
        change()
        assertEquals(1, starts)
    }

    @Test fun M1_waitForSameUidIncludingMicSwitch() {
        start()
        for (input in listOf("empty", "unread", "10370:VC:null", "10371:MIC:false")) {
            fresh = verdict(input)
            change()
            assertEquals(0, starts)
        }
        fresh = verdict("10370:MIC:false", "empty")
        change()
        change()
        assertEquals(1, starts)
        gate.end()
        assertTrue(lines.single().startsWith("QUIRK"))
    }

    @Test fun R2A_clearSiblingStartsImmediatelyInEitherOrder() {
        for (cap in listOf("10370:MIC:true,10370:VC:false", "10370:VC:false,10370:MIC:true", "10370:VC:true,10370:MIC:false")) {
            fresh = verdict(cap)
            start()
        }
        assertEquals(3, starts)
        assertTrue(queue.isEmpty())
        assertTrue(lines.isEmpty())
    }

    @Test fun R2B_clearSiblingReleasesPendingOnce() {
        start()
        fresh = verdict("10370:MIC:true,10370:VC:false")
        change()
        change()
        assertEquals(1, starts)
    }

    @Test fun R2C_dipDuringPreparationRestoresWaitUntilFreshClearOrHangup() {
        for (hangUp in listOf(false, true)) {
            gate = episode()
            starts = 0
            fresh = verdict("10370:VC:true")
            var preparations = 0
            val request = StartRequest(1, fresh, 0, false, false, 0L, "start", 0L, 0L) { true }
            gate.start(request, { fresh }) { live ->
                assertTrue(live.isLive())
                if (++preparations == 1) endSeen.mark()
                if (live.isLive() && !live.deferForDip()) starts++
            }
            fresh = verdict("10370:VC:false")
            change()
            assertEquals(0, starts)
            if (hangUp) gate.end()
            endSeen.clear()
            fresh = verdict("10370:VC:true")
            change()
            assertEquals(0, starts)
            fresh = verdict("10370:MIC:false")
            change()
            change()
            assertEquals(if (hangUp) 0 else 1, starts)
            assertEquals(if (hangUp) 1 else 2, preparations)
        }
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
        assertEquals(listOf("Call ended before the call app microphone was confirmed unsilenced. No recording started."), lines.drop(1))
    }

    @Test fun M1_endDuringFreshReadCancelsStart() {
        start { gate.end() }
        fresh = verdict("10370:VC:false")
        change()
        assertEquals(0, starts)
        assertEquals(2, lines.size)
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
