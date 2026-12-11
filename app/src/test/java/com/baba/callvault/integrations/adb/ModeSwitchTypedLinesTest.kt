package com.baba.callvault.integrations.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.BringUpCaller
import com.baba.callvault.server.BringUpProcessLines
import com.baba.callvault.server.SuccessorArrival
import com.baba.callvault.server.StaleClearLine
import com.baba.callvault.server.SwitchWords
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import com.baba.callvault.utils.safelog.templates.SwitchLines
import com.baba.callvault.utils.safelog.templates.AdbLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * G12-B2 A2 (BabApps #484): the mode switch and the recorder bring-up say their lines through typed templates, and each keeps the bytes it had.
 * The goldens spell the OLD text out literally (or rebuild it with the old formula), so a template that drifts fails here; the sink tests go
 * through the real writer, where the report redactor sees the line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModeSwitchTypedLinesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun events(): String {
        AlwaysOnWriter.drainForTest()
        return UsbDebuggingEvents.readForReport(context).orEmpty()
    }

    // ---- BoundedCall: the name is closed, and its lines say what they said ----

    @Test
    fun `a bounded name is held under the text its template says`() {
        for (name in BoundedName.entries) {
            assertEquals(name.name, name.word.text, name.key)
                    }
        assertEquals(BoundedName.entries.size, BoundedName.entries.map { it.key }.toSet().size)
    }

    @Test
    fun `a typed bounded call says a hung and a busy line with the old words`() {
        BoundedCall.forgetForTest()
        val typed = mutableListOf<String>()
        val text = mutableListOf<String>()
        val release = java.util.concurrent.CountDownLatch(1)
        BoundedCall.run<String>(BoundedName.SHUTDOWN_WD, 100, { typed += it.render() }) {
            while (release.count > 0) { try { release.await(20, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { } }
            "late"
        }
        BoundedCall.run<String>(BoundedName.SHUTDOWN_WD, 100, { text += it.render() }) { "never runs" }
        assertEquals(listOf("cv-shutdown-wd did not finish in 100 ms; gave up (the work may be hung)"), typed)
        assertEquals(listOf("cv-shutdown-wd: the previous call is still running; this one was not started"), text)
        release.countDown()
        BoundedCall.forgetForTest()
    }

    @Test
    fun `a throw in a typed bounded call names the class and our frame, never the message`() {
        BoundedCall.forgetForTest()
        val typed = mutableListOf<String>()
        BoundedCall.run<String>(BoundedName.WD_EVIDENCE, 2_000, { typed += it.render() }) { throw IllegalStateException("Dana Cohen 0541234567") }
        assertEquals(1, typed.size)
        assertTrue(typed.single(), typed.single().startsWith("cv-wd-evidence threw IllegalStateException"))
        assertFalse(typed.single(), typed.single().contains("Dana") || typed.single().contains("0541234567"))
        BoundedCall.forgetForTest()
    }

    // ---- Wireless debugging lines ----

    @Test
    fun `the time in a shutdown line is the old yyyy-MM-dd HH-mm-ss text`() {
        val ms = 1_764_400_212_000L
        val old = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))
        assertEquals(old, SafeLine.of(AdbLines.SYSTEM_PROPERTY, WdWords.stamp(ms)).render())
        assertEquals("<time>", SafeLine.of(AdbLines.SYSTEM_PROPERTY, WdWords.stamp(5_000L)).render())
    }

    @Test
    fun `the line after a reboot reads as it did, and survives the report redactor`() {
        val record = ShutdownWdRecord(bootCount = 7, atMs = 1_764_400_212_000L, before = 0, decision = "SWITCH_ON", after = 1)
        val line = ShutdownWdRecord.afterBootLine(record, bootCountNow = 8, wdNow = 0)!!
        val at = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(record.atMs))
        assertEquals("after the reboot: Wireless debugging now=0; at shutdown ($at) it read before=0, CallVault decided SWITCH_ON, after our write=1", line.render())
        TransportTimeline.event(context, line)
        assertTrue(events(), events().contains("after the reboot: Wireless debugging now=0; at shutdown (") && events().contains("CallVault decided SWITCH_ON, after our write=1"))
    }

    @Test
    fun `a reason given as text is a sentence of the closed table or other`() {
        assertEquals("user off", WdWords.why("user off").render())
        assertEquals("off settled: ${WirelessDebuggingSettledVerdict.USER.name}", WdWords.why("off settled: USER").render())
        assertEquals("<other>", WdWords.why("off settled: Dana").render())
        assertEquals("<other>", WdWords.why("the user tapped Dana Cohen").render())
    }

    @Test
    fun `the evidence verdicts read as they did`() {
        val e = WdEvidence(Probe.YES, Probe.NO, Probe.UNAVAILABLE)
        assertEquals(WdEvidence.describe(e), WdWords.evidence(e).render())
    }

    @Test
    fun `the saved shutdown decision is an enum name or the one refused word, else other`() {
        assertEquals("SWITCH_ON", WdWords.decision("SWITCH_ON").render())
        assertEquals("SWITCH_ON_NOT_WRITTEN", WdWords.decision(ShutdownWdRecord.DECISION_NOT_WRITTEN).render())
        assertEquals("<other>", WdWords.decision("Dana").render())
    }

    // ---- the switch and the bring-up ----

    @Test
    fun `a switch cause code is a closed word`() {
        assertEquals("NO_ANSWER", SwitchWords.cause("NO_ANSWER").render())
        assertEquals("NOT_READY_NOT_RUNNING", SwitchWords.cause("NOT_READY_NOT_RUNNING").render())
        assertEquals("<other>", SwitchWords.cause("Dana's phone").render())
        assertEquals("-", SwitchWords.causeOrNone(null).render())
    }

    @Test
    fun `the switch lines read as the old strings`() {
        fun seq(n: Int) = Arg.seq(n)
        assertEquals("mode switch id=3: ended by IllegalStateException", SafeLine.of(SwitchLines.SW_TX_ENDED_BY, seq(3), Arg.cls(IllegalStateException())).render())
        assertEquals(
            "mode switch STANDALONE→SHIZUKU id=3: up (source serving=true, cause=-)",
            SafeLine.of(
                SwitchLines.SW_TX_RESULT, Arg.code(com.baba.callvault.data.PrivilegedMode.STANDALONE), Arg.code(com.baba.callvault.data.PrivilegedMode.SHIZUKU), seq(3),
                SwitchWords.word(SwitchLines.SW_UP), Arg.flag(true), SwitchWords.causeOrNone(null),
            ).render(),
        )
        assertEquals("mode switch refused: another switch (id 2) is running", SafeLine.of(SwitchLines.SW_RUN_REFUSED_RUNNING, seq(2)).render())
        assertEquals("switch phase GATE, ending in SHIZUKU", SafeLine.of(SwitchLines.SW_DELIVERY_PHASE, Arg.code(com.baba.callvault.server.SwitchPhase.GATE), Arg.code(com.baba.callvault.data.PrivilegedMode.SHIZUKU)).render())
    }

    @Test
    fun `the bring-up lines name the caller as a constant, never a frame`() {
        assertEquals(
            "recorder bring-up by DAEMON_KEEP_ALIVE_SERVICE: the call's start ended; the run goes on for the 2 other caller(s) waiting for it",
            SafeLine.of(SwitchLines.SW_BU_CALL_START_ENDED, Arg.code(BringUpCaller.DAEMON_KEEP_ALIVE_SERVICE), Arg.count(2)).render(),
        )
        assertEquals(BringUpCaller.DAEMON_KEEP_ALIVE_SERVICE, BringUpCaller.ofClass("com.baba.callvault.services.recording.DaemonKeepAliveService\$tick\$1"))
        assertEquals(BringUpCaller.OTHER, BringUpCaller.ofClass("com.bank.app.Dana"))
    }

    @Test
    fun `the process list keeps the user, pids and start clock and drops the install path`() {
        val ps = """
            shell 4242 1 10:12:34 app_process -Djava.class.path=/data/app/~~x9/com.baba.callvault-q1/base.apk /system/bin --nice-name=com.baba.callvault:recorder com.baba.callvault.server.RecorderServer
            u0_a123 777 1 Nov29 setsid something callvault
            radio 12 1 00:00:01 /vendor/bin/other
        """.trimIndent()
        val line = BringUpProcessLines.of(ps).render()
        assertTrue(line, line.contains("shell pid=4242 ppid=1 stime=10:12:34 app_process (CallVault's recorder)"))
        assertFalse(line, line.contains("/data/app") || line.contains("base.apk"))
        assertTrue(line, line.contains("app_process (CallVault's recorder) apk=installed"))
        assertEquals(SwitchLines.SW_PS_APK_PUSHED, BringUpProcessLines.installKind("app_process -Djava.class.path=/data/local/tmp/callvault.apk x"))
        assertEquals(SwitchLines.SW_PS_APK_OTHER, BringUpProcessLines.installKind("app_process -Djava.class.path=/odd/place/callvault.apk x"))
        assertEquals(null, BringUpProcessLines.installKind("setsid something callvault"))
        TransportTimeline.event(context, BringUpProcessLines.of(ps))
        assertTrue(events(), events().contains("shell pid=4242 ppid=1 stime="))
        assertEquals("process list unreadable", BringUpProcessLines.of(null).render())
        assertEquals("no recorder-looking process", BringUpProcessLines.of("root 1 0 00:00:01 init").render())
    }

    @Test
    fun `the clear-leftovers answer reads as the old sentences`() {
        assertEquals("the recorder gave no count of what it cleared (an older recorder)", StaleClearLine.describe(""))
        assertEquals("the recorder has not run its clear", StaleClearLine.describe("none"))
        assertEquals("cleared 2 other recorder process(es), 1 could not be killed; 3 process entries could not be read", StaleClearLine.describe("v1;cleared=2;failed=1;unreadable=3"))
        assertEquals(null, StaleClearLine.describe("v1;cleared=0;failed=0;unreadable=0"))
        assertEquals("the recorder's count could not be read", StaleClearLine.describe("v2;x"))
        assertEquals(
            "the recorder's clear stopped at its bound (timeout) after clearing 2 other recorder process(es), 1 could not be killed; the rest is unknown; 4 process entries could not be read",
            StaleClearLine.describe("unknown:timeout;cleared=2;failed=1;unreadable=4"),
        )
        assertEquals("the recorder could not tell which processes to clear (busy); nothing was killed", StaleClearLine.describe("unknown:busy"))
    }

    @Test
    fun `a successor is refused by a closed reason and the line carries its old words`() {
        assertEquals(
            "mic heal: successor recorder refused and told to exit: the nonce is not the one asked for",
            SafeLine.of(SwitchLines.SW_MH_REFUSED, Arg.line(SafeLine.of(SuccessorArrival.RefuseWhy.NONCE_NOT_ASKED_FOR.word))).render(),
        )
        assertEquals("a recording is running", SafeLine.of(SuccessorArrival.RefuseWhy.RECORDING_RUNNING.word).render())
    }

    @Test
    fun `the placeholder word is one word`() {
        assertEquals("<other>", SafeLine.of(MiscLines.WORD_OTHER).render())
    }

    @Test
    fun `the episode fact the app parses keeps its bytes`() {
        val episodes = com.baba.callvault.server.CallEpisodes()
        episodes.onPoll(true)
        episodes.onPoll(null)
        assertEquals("call_episodes=1 unreadable=1", episodes.fact())
        assertEquals("call_episodes=1 unreadable=1", episodes.factLine().render())
        assertEquals("none", com.baba.callvault.server.echo.EchoAligner().lastEstimateLine.render())
    }

    @Test
    fun `the journal sink says why it broke through a closed word`() {
        val said = mutableListOf<String>()
        val sink = com.baba.callvault.media.journal.StreamJournalSink(
            object : java.io.OutputStream() { override fun write(b: Int) = throw java.io.IOException("Dana Cohen") }, { 0L }, { said += it.render() },
        )
        sink.format(48_000, 1, byteArrayOf(1, 2), 20_000)
        assertEquals(listOf("journal: broken reason=format_threw; the recording goes on without it"), said)
    }
}
