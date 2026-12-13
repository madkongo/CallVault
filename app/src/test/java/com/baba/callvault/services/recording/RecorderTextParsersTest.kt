/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.CaptureFaultLines
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.HostAudioRecord
import com.baba.callvault.server.MicMuteWatch
import com.baba.callvault.server.MicYield
import com.baba.callvault.server.QuietMicStreak
import com.baba.callvault.server.ReadFaultTally
import com.baba.callvault.server.VoipSyncLedger
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #484 R2 round 2: the recorder's own text keeps its words and numbers through the typed parsers (review G12B2R2-R1-G-H1, M1). Each
 * sample is built by the recorder's own producer, and the typed line must render the same bytes through the real sink.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderTextParsersTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val decisions get() = File(app.filesDir, "call_decisions.txt")
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")

    @Before fun setUp() { AlwaysOnWriter.resetForTest(); shared.delete(); decisions.delete(); ReportedFailureClasses.resetForTest() }
    @After fun tearDown() { AlwaysOnWriter.resetForTest(); shared.delete(); decisions.delete() }

    private fun bodies(file: File): List<String> {
        AlwaysOnWriter.drainForTest()
        return file.takeIf { it.exists() }?.readLines().orEmpty().map { it.replace(Regex("""^\S+ \S+@\d+ """), "") }
    }

    private fun rendered(t: VoipLines, arg: Arg): String = SafeLine.of(t, arg).render()

    private fun assertSame(prefix: String, template: VoipLines, legacy: String, typed: Arg?) {
        assertTrue("no parser knew: $legacy", typed != null)
        assertEquals(prefix + legacy, rendered(template, typed!!))
    }

    // ---- mic contention ----

    @Test
    fun `mic contention keeps the pack, source, retake, timings, clauses and action, for every variant`() {
        val state = MicYield.ClientState("com.whatsapp", "VOICE_COMMUNICATION", silenced = true, silencedAfterOurStart = true)
        for (own in listOf(true, false)) for (confirmed in listOf(true, false, null)) for (action in MicYield.Action.entries) {
            val legacy = MicYield.evidenceLine(state.copy(silencedAfterOurStart = own), 3400, 2, 12, action, confirmed)
            assertSame("app call mic contention: ", VoipLines.CO_MIC_CONTENTION, legacy, RecorderHealthText.micContention(legacy))
        }
    }

    @Test
    fun `an unknown audio source reads UNRECOGNISED and the rest is kept`() {
        val legacy = MicYield.evidenceLine(MicYield.ClientState("com.whatsapp", "SOMETHING_NEW", true), 10, 1, 2)
        val out = rendered(VoipLines.CO_MIC_CONTENTION, RecorderHealthText.micContention(legacy)!!)
        assertTrue(out, out.contains("(src=UNRECOGNISED)") && out.contains("seen 10ms") && out.contains("action=kept re-taking"))
    }

    // ---- mute, quiet ----

    @Test
    fun `mute lines from the real watch keep their milliseconds`() {
        var muted: Boolean? = false
        val watch = MicMuteWatch({ muted })
        watch.sample(0)
        muted = true; watch.sample(1234)
        muted = false; watch.sample(2000)
        val lines = watch.diagnostics(retakesAvoided = 3).lines()
        assertTrue(lines.toString(), lines.size >= 3)
        for (l in lines) assertSame("app call mic mute: ", VoipLines.CO_MIC_MUTE, l, RecorderHealthText.mute(l))
    }

    @Test
    fun `an unreadable mute state keeps its class and drops the message`() {
        val newer = "VoIP mic mute state unreadable (threw SecurityException); re-takes behave as without mute detection"
        val older = "VoIP mic mute state unreadable (threw SecurityException: uid 10123 may not read /data/user/0/x); re-takes behave as without mute detection"
        assertEquals(newer, rendered(VoipLines.CO_MIC_MUTE, RecorderHealthText.mute(newer)!!).removePrefix("app call mic mute: "))
        assertEquals(newer, rendered(VoipLines.CO_MIC_MUTE, RecorderHealthText.mute(older)!!).removePrefix("app call mic mute: "))
        val none = "VoIP mic mute state unreadable (returned no answer); re-takes behave as without mute detection"
        assertSame("app call mic mute: ", VoipLines.CO_MIC_MUTE, none, RecorderHealthText.mute(none))
        val unknown = "VoIP mic mute state unreadable (threw NotAListedException); re-takes behave as without mute detection"
        assertTrue(rendered(VoipLines.CO_MIC_MUTE, RecorderHealthText.mute(unknown)!!).contains("threw unrecognised (unknown classes seen since the app process started: 1)"))
    }

    @Test
    fun `the fixed stale-mute verdicts are the words the recorder writes`() {
        val source = File("src/main/java/com/baba/callvault/server/NearCapture.kt").readText().replace("\"\n                \"", "")
        for (t in listOf(
            VoipLines.RT_MUTE_STALE_LIVE, VoipLines.RT_MUTE_STALE_NOT_CAPTURING, VoipLines.RT_MUTE_STALE_UNKNOWN,
            VoipLines.RT_MUTE_BEGAN_LIVE, VoipLines.RT_MUTE_BEGAN_NOT,
        )) {
            assertTrue(t.name, source.contains(t.text.replace("\\", "")) || source.replace("\" +\n                \"", "").contains(t.text))
            assertSame("app call mic mute: ", VoipLines.CO_MIC_MUTE, t.text, RecorderHealthText.mute(t.text))
        }
        val max = "VoIP stale mute: ${com.baba.callvault.server.NearCapture.MAX_STALE_RESCUES} re-takes already made and the mic is still zero; no more re-takes under this mute"
        assertSame("app call mic mute: ", VoipLines.CO_MIC_MUTE, max, RecorderHealthText.mute(max))
    }

    @Test
    fun `quiet lines from the real streak keep their counts and milliseconds`() {
        val streak = QuietMicStreak(limit = 2)
        repeat(8) { streak.onChunk(allZero = true, paused = false, silencedOnRun = { false }) }
        val text = streak.diagnostics()
        assertTrue(text.isNotEmpty())
        for (l in text.lines()) assertSame("app call mic quiet: ", VoipLines.CO_MIC_QUIET, l, RecorderHealthText.quiet(l))
        val ended = "VoIP near mic quiet after the call audio ended (mode left call mode at 4321ms): no re-take"
        assertEquals(ended, rendered(VoipLines.CO_MIC_QUIET, RecorderHealthText.quiet(ended)!!).removePrefix("app call mic quiet: "))
    }

    // ---- health: sync, faults, finish ----

    @Test
    fun `the sync summary keeps the offsets, the side counters and the first-second peaks`() {
        val ledger = VoipSyncLedger(48_000, 480)
        val legacy = ledger.summary(480_000, 10_300_000_000L) + " firstSecondPeak near=1200 far=800 nearSpeechMs=3100"
        assertSame("normal-mode app call capture health: ", VoipLines.CO_NORMAL_CAPTURE_HEALTH, legacy, RecorderHealthText.sync(legacy))
    }

    @Test
    fun `T17 a read-fault line with the recovered and lost time is accepted`() {
        val text = ReadFaultTally(sumLost = true).also { it.onRead(-6, 0); it.noteNoAudio(2_000); it.onRead(4096, 2_020); it.onRead(-6, 3_000); it.noteNoAudio(4_000); it.closeRunRecovered(4_000) }.summary()!!
        assertTrue(text, text.contains("recoveredMs=1000") && text.contains("lostMs=2000"))
        assertTrue("the app parser accepts the new tail: $text", RecorderHealthText.readFaults(text) != null)
        assertTrue("and the old line without it", RecorderHealthText.readFaults("readErrors=1 longestRun=1 longestRunMs=2000") != null)
    }

    @Test
    fun `fault, read-fault and finish lines from their producers keep every value`() {
        val tally = ReadFaultTally().also { it.onRead(-6, 0); it.onRead(0, 10); it.onRead(-3, 50) }
        val lines = listOf(
            "VoIP capture finish: eos=false mux=threw wedged=true",
            "VoIP encoder wedged: it took no input for 2000 ms",
            CaptureFaultLines.voipSideEnded("near", -6, 91_000),
            CaptureFaultLines.voipSideEnded("far", -77, 5),
            "VoIP resume (far) opened a mic record while the capture was ending; released it at once (#1)",
            "VoIP stop: 2 feeder thread(s) still reading after 1500ms; releasing the records anyway",
            "VoIP stop: the capture thread is still finishing the file after 3000ms; it finishes on its own",
            tally.summary()!!,
            FinishLine.line(42, FinishLine.State.FINALISED, true, true),
            FinishLine.previous(FinishLine.line(41, FinishLine.State.UNFINALISED, null, false)),
        )
        for (l in lines) assertSame("normal-mode app call capture health: ", VoipLines.CO_NORMAL_CAPTURE_HEALTH, l.removeSuffix(" unreturnedMs=0"), RecorderHealthText.healthLine(l))
    }

    @Test
    fun `a thread failure keeps its class and place and an old recorder's message is not printed`() {
        // The frame's method is not kept (class and line name the place).
        val newer = CaptureFaultLines.threadFailed("VoIP capture loop", "IllegalStateException (at VoipCaptureSession.start:123)")
        assertEquals(
            "normal-mode app call capture health: " + newer.replace("VoipCaptureSession.start:123", "VoipCaptureSession:123"),
            rendered(VoipLines.CO_NORMAL_CAPTURE_HEALTH, RecorderHealthText.fault(newer)!!),
        )
        val older = CaptureFaultLines.threadFailed("VoIP capture loop", "open failed: /storage/emulated/0/Calls/Dana Cohen.ogg")
        val out = rendered(VoipLines.CO_NORMAL_CAPTURE_HEALTH, RecorderHealthText.fault(older)!!)
        assertTrue(out, !out.contains("Dana") && !out.contains("Cohen") && out.startsWith("normal-mode app call capture health: VoIP capture loop failed and the capture ended there: "))
    }

    @Test
    fun `the whole health text keeps each line, counts an unknown one and adds nothing when all are known`() {
        val known = listOf("VoIP encoder wedged: it took no input for 2000 ms", FinishLine.line(7, FinishLine.State.FINALISED, true, true))
        assertEquals(
            "normal-mode app call capture health: " + known.joinToString("\n"),
            SafeLine.of(VoipLines.CO_NORMAL_CAPTURE_HEALTH, RecorderHealthText.health(known.joinToString("\n"))).render(),
        )
        val withUnknown = SafeLine.of(VoipLines.CO_NORMAL_CAPTURE_HEALTH, RecorderHealthText.health(known[0] + "\nsomething the recorder never wrote")).render()
        assertTrue(withUnknown, withUnknown.endsWith("\n(+1 unrecognised)") && withUnknown.contains("VoIP encoder wedged: it took no input for 2000 ms"))
    }

    // ---- recovery ----

    @Test
    fun `a recovery summary from the real log keeps every step, class, layout and the shellApp state`() {
        val log = CaptureRecoveryLog(shellAppState = { "installed(process uid)" })
        HostAudioRecord.buildWithRecovery(
            "VoIP far-party sink",
            build = { throw NullPointerException("Attempt to invoke virtual method 'java.lang.String android.content.Context.getOpPackageName()' on a null object reference").also { it.stackTrace = emptyArray() } },
            bypass = { throw NoSuchFieldException("mChannelCount").also { it.stackTrace = emptyArray() } },
            repair = { false },
            recovery = log,
        )
        log.note("capture fault", CaptureFaultLines.voipSideEnded("far", -6, 500))
        log.note("VoIP near (resume)", "normal")
        val summary = log.drain()
        assertTrue(summary.isNotEmpty())
        assertEquals("app call capture recovery: $summary", rendered(VoipLines.CO_CAPTURE_RECOVERY, RecorderRecoveryText.summary(summary)).let { it })
    }

    @Test
    fun `the attribution step of an Android 12 rebuild is a known word and is not a skeleton`() {
        for (path in com.baba.callvault.server.AttributionChoice.Path.entries) {
            val text = "VoIP far-party sink=ctor crashed(NullPointerException) > rebuilt(old layout) > attribution(${path.word})"
            val out = RecorderRecoveryText.summary("sink=ctor crashed(NullPointerException) > rebuilt(old layout) > attribution(${path.word})").render()
            assertTrue(text + " -> " + out, out.endsWith("attribution(${path.word})"))
        }
    }

    @Test
    fun `the G3 and G7 mute verdict lines are known words and are found in the health text for the always-on log`() {
        for (v in listOf(VoipLines.RT_MUTE_STALE_UNTOLD, VoipLines.RT_MUTE_STALE_NO_RETAKE, VoipLines.RT_NEAR_SILENCED_AT_START)) {
            assertEquals(v.text, RecorderHealthText.mute(v.text)?.render())
            assertEquals(listOf(v.text), com.baba.callvault.server.MicMuteWatch.verdictLinesIn("x\n${v.text}\ny"))
        }
    }

    @Test
    fun `a missing-fields reason keeps the field names`() {
        val reason = CaptureRecoveryLog.reason(com.baba.callvault.server.ChannelFieldsMissing(listOf("mChannelMasks", "mChannelCount"), "x").also { it.stackTrace = emptyArray() })
        assertEquals("ChannelFieldsMissing: missing: mChannelMasks, mChannelCount", reason)
        assertEquals(reason, RecorderFailureText.parse(reason).render())
    }

    // ---- the recorder start's words, owners ----

    @Test
    fun `the recorder start words keep old_recorder and the class`() {
        // The recorder start's lines are typed at the source now (RecorderStart), so no parser reads them back; the bytes are the old ones.
        assertEquals("journal: off reason=old_recorder", com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.RecorderLines.RS_JOURNAL_OFF_OLD).render())
        val level = "journal: the recorder's level could not be read (IllegalStateException); this start uses the old method, the next one asks again"
        assertEquals(level, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.RecorderLines.RS_LEVEL_UNREADABLE, com.baba.callvault.utils.safelog.Arg.cls(IllegalStateException())).render())
    }

    @Test
    fun `the owners line keeps the usage, content type and source words, and the whole line`() {
        val owners = VoipNormalModePolicy.Owners(
            players = listOf(VoipNormalModePolicy.Player(10123, "USAGE_VOICE_COMMUNICATION", "CONTENT_TYPE_SPEECH"), VoipNormalModePolicy.Player(10124, "USAGE_MEDIA", "CONTENT_TYPE_MUSIC")),
            recorders = listOf(VoipNormalModePolicy.Recorder(10123, "com.whatsapp", "VOICE_COMMUNICATION")),
        )
        val line = VoipNormalModePolicy.ownersLine(owners, setOf("com.whatsapp"), setOf("com.whatsapp")) { com.baba.callvault.data.voip.VoipCallApps.Standing.NONE }.render()
        assertTrue(line, line.contains("VOICE_COMMUNICATION/SPEECH,MEDIA/MUSIC") && line.contains("VOICE_COMMUNICATION"))
        assertTrue(line, !line.contains("<word>"))
    }

    // ---- sink level and ReDoS ----

    @Test
    fun `through the real sink the contention line is written word for word`() {
        val legacy = MicYield.evidenceLine(MicYield.ClientState("com.whatsapp", "VOICE_COMMUNICATION", true), 3400, 2, 12, MicYield.Action.YIELD, true)
        CallEndLog.record(app, SafeLine.of(VoipLines.CO_MIC_CONTENTION, RecorderHealthText.micContention(legacy)!!))
        val written = bodies(shared)
        assertTrue(written.toString(), written.any { it.endsWith("app call mic contention: $legacy") })
    }

    @Test
    fun `every parser returns within 50 ms on 64 KB of garbage and the callers fall back to a skeleton`() {
        val garbage = ("a".repeat(31) + " ").repeat(2048)
        val garbageDigits = "9".repeat(65_536)
        val parsers: List<Pair<String, (String) -> Any?>> = listOf(
            "micContention" to RecorderHealthText::micContention, "mute" to RecorderHealthText::mute, "quiet" to RecorderHealthText::quiet,
            "sync" to RecorderHealthText::sync, "fault" to RecorderHealthText::fault, "readFaults" to RecorderHealthText::readFaults,
            "finish" to RecorderHealthText::finish, "health" to { s -> RecorderHealthText.health(s).render() },
            "failure" to { s -> RecorderFailureText.parse(s).render() }, "recovery" to { s -> RecorderRecoveryText.summary(s).render() },
        )
        for ((name, parse) in parsers) for (input in listOf(garbage, garbageDigits, "MIC_CONTENTION: " + "x".repeat(65_536), "sink=" + "a > ".repeat(16_000))) {
            val t0 = System.nanoTime()
            val out = parse(input)
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("$name took $ms ms", ms < 50)
            if (name in setOf("micContention", "mute", "quiet", "sync", "fault", "readFaults", "finish")) assertEquals("$name must not match garbage", null, out)
        }
    }
}
