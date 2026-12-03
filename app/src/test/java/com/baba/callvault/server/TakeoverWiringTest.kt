package com.baba.callvault.server

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 slice (a): the takeover is reached from the real recorder, not only from the class that holds its logic. Source-text
 * tests of RecorderServiceImpl.kt, with each function body found by brace matching (no fixed character window).
 */
class TakeoverWiringTest {
    private val cl = GuardKit.clean(File(GuardKit.mainRoot, "server/RecorderServiceImpl.kt").readText())

    private fun body(name: String): String {
        val fn = GuardKit.functions(cl).firstOrNull { it.name == name } ?: error("no function $name in RecorderServiceImpl.kt: update this test")
        return cl.masked.substring(fn.bodyStart, fn.bodyEnd + 1)
    }

    @Test
    fun `both start paths claim the recording latch through RecordingLatch, so a running takeover refuses them (M5)`() {
        assertTrue(body("startRecordingWith").contains("RecordingLatch.claim("))
        assertTrue(body("startVoipRecordingWith").contains("RecordingLatch.claim("))
        assertFalse("no start path may claim the latch around the takeover flag", cl.masked.contains("recordingActive.compareAndSet(false, true)"))
    }

    @Test
    fun `stopHandoff and destroy go through the takeover's never-waiting stop (M1, M4)`() {
        assertTrue(body("stopHandoff").contains("takeover.stop()"))
        val destroy = body("destroy")
        assertTrue(destroy.contains("takeover.stop()"))
        assertTrue("the takeover's record is taken BEFORE exitProcess", destroy.indexOf("takeover.stop()") < destroy.indexOf("exitProcess"))
        assertFalse("stopHandoff never takes the takeover lock", body("stopHandoff").contains("lock"))
    }

    @Test
    fun `the first delivery of a call opens the takeover state under the capture gate`() {
        val start = body("startHandoff")
        assertTrue(start.contains("takeoverState.onDelivery()"))
        assertTrue("under the gate, before the delivery", start.indexOf("synchronized(captureGate)") < start.indexOf("takeoverState.onDelivery()"))
        assertTrue(start.indexOf("takeoverState.onDelivery()") < start.indexOf("HandoffSource.deliverToApp("))
        assertTrue("a delivery is refused while a takeover runs, before it can open a second capture", start.contains("takeoverState.isBusy()"))
        assertTrue(start.indexOf("takeoverState.isBusy()") < start.indexOf("takeoverState.onDelivery()"))
    }

    @Test
    fun `the recorder is busy while a takeover runs, so the stray release and a successor refuse`() {
        assertTrue(body("busyReason").contains("takeoverState.isBusy()"))
    }

    @Test
    fun `the stray release waits for the takeover lock only briefly and refuses on expiry (N1)`() {
        val stray = body("releaseStrayCaptures")
        assertTrue(stray.contains("tryLock(TakeoverTiming.STRAY_LOCK_WAIT_MS"))
        assertFalse(stray.contains(".lock.lock()"))
    }

    @Test
    fun `takeOverCapture is answered by the takeover, and the trace is a dump key`() {
        assertTrue(body("takeOverCapture").contains("takeover.takeOver("))
        assertTrue(body("diagnosticDump").contains("TakeoverTrace.DUMP_KEY"))
    }

    @Test
    fun `no recorder code takes the takeover lock without a bound`() {
        val sources = GuardKit.mainSources().filter { it.first.startsWith("server/") }
        val unbounded = sources.filter { (_, src) -> Regex("""takeover\.lock\.lock\(\)|takeoverLock\.lock\(\)""").containsMatchIn(src) }.map { it.first }
        assertEquals(emptyList<String>(), unbounded)
    }
}
