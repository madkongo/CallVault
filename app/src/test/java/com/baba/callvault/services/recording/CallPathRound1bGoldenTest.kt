/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.CallStartSerials
import com.baba.callvault.server.CaptureRoute
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.system.storage.CallGuard
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.LogSalt
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #484, batch R1 round 1b: the call guard, the carrier wait, the own-capture hand-over and the route read as typed lines.
 * Every line renders the text it had as a String (written out literally here); the typed and the String guard write the same file line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallPathRound1bGoldenTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val shared get() = File(context.filesDir, "usb_debugging_events.txt")

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
        context.getSharedPreferences("folder_call_guard", Context.MODE_PRIVATE).edit().clear().commit()
        (context.getSystemService(AudioManager::class.java)).mode = AudioManager.MODE_IN_COMMUNICATION
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        LogSalt.resetForTest()
    }

    private fun folderLines(): List<String> {
        AlwaysOnWriter.drainForTest()
        return UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { it.contains("folder: ") }
    }

    private fun clearGuard() = context.getSharedPreferences("folder_call_guard", Context.MODE_PRIVATE).edit().clear().commit()

    @OptIn(LegacyAlwaysOnLine::class)
    @Test
    fun `the typed guard writes the same wait line as the String guard`() {
        assertTrue(CallGuard.shouldSkip(context, SafeLine.of(CallLines.GUARD_TRIGGER_CATALOG_SEED)))
        val typed = folderLines().single().substringAfter("folder: ")
        clearGuard()
        shared.delete()
        assertTrue(CallGuard.shouldSkip(context, "catalog seed"))
        val legacy = folderLines().single().substringAfter("folder: ")
        assertEquals("checks wait for the call to end (catalog seed; audio mode 3, phone call false)", typed)
        assertEquals(legacy, typed)
    }

    @Test
    fun `the four typed triggers print the words the Strings had`() {
        assertEquals("Drive move proofs", CallWords.word(CallLines.GUARD_TRIGGER_DRIVE_PROOFS).render())
        assertEquals("Drive presence pass", CallWords.word(CallLines.GUARD_TRIGGER_DRIVE_PRESENCE).render())
        assertEquals("duration backfill", CallWords.word(CallLines.GUARD_TRIGGER_DURATION_BACKFILL).render())
        assertEquals("catalog seed", CallWords.word(CallLines.GUARD_TRIGGER_CATALOG_SEED).render())
    }

    @Test
    fun `a stuck audio mode writes the override line once, as an important line`() {
        val longAgo = System.currentTimeMillis() - CallGuard.STUCK_AFTER_MS - 60_000L
        context.getSharedPreferences("folder_call_guard", Context.MODE_PRIVATE).edit().putLong("streak_start", longAgo).putInt("skips", 4).commit()
        assertTrue(!CallGuard.shouldSkip(context, SafeLine.of(CallLines.GUARD_TRIGGER_DRIVE_PROOFS)))
        assertEquals(
            listOf("the audio mode has said 'in a call' for over 30 min with no phone call (4 checks skipped); checking anyway"),
            folderLines().map { it.substringAfter("folder: ") },
        )
    }

    @Test
    fun `the folder line keeps its prefix and the rate-limit note`() {
        assertEquals("folder: carrier wait: the late-start gate opened", SafeLine.of(CallLines.FOLDER_LINE, Arg.line(SafeLine.of(CallLines.WAIT_GATE_OPENED))).render())
        assertEquals(
            "folder: up (3 earlier folder lines dropped by the rate limit)",
            SafeLine.of(CallLines.FOLDER_LINE_DROPPED, Arg.line(SafeLine.of(CallLines.WAIT_UP)), Arg.count(3)).render(),
        )
    }

    // ---- the carrier wait ----

    private class Run(
        val lineReads: (Int) -> CarrierRecorderWait.Line,
        val gate: () -> CarrierRecorderWait.GateBlock?,
        val stopInBringUp: Boolean = false,
    ) {
        val serials = CallStartSerials()
        var now = 100_000L
        val lines = mutableListOf<String>()
        private var reads = 0

        fun run() = CarrierRecorderWait(
            budget = serials.onAcceptedStart(now),
            line = { lineReads(reads++) },
            newCallAnnounced = { false },
            bringUp = { if (stopInBringUp) serials.onStop(); true },
            connected = { true },
            nudged = { false },
            gate = gate,
            clock = { now },
            sleep = { now += it; if (now > 103_000L) serials.onStop() },
            log = { lines += it.render() },
        ).awaitRecorder()
    }

    @Test
    fun `the wait logs entry, the attempt and why a late start is held, with the words it had`() {
        val r = Run({ CarrierRecorderWait.Line.OFFHOOK }, { CarrierRecorderWait.GateBlock.APP_CALL_RECORDED })
        r.run()
        assertEquals("carrier wait: entered (every path failed; the call is off-hook)", r.lines[0])
        assertEquals("carrier wait: attempt 1: recorder up", r.lines[1])
        assertEquals("carrier wait: recorder up but no late start yet: an app call is being recorded; the gate is re-read every second", r.lines[2])
    }

    @Test
    fun `each gate word and the call-state word print as the Strings did`() {
        val words = mapOf(
            CarrierRecorderWait.GateBlock.APP_CALL_RECORDED to "an app call is being recorded",
            CarrierRecorderWait.GateBlock.LOOKS_LIKE_APP_CALL to "it looks like an app call",
            CarrierRecorderWait.GateBlock.TELECOM_NO_CALL to "Telecom does not report a phone call",
        )
        for ((block, text) in words) {
            val r = Run({ CarrierRecorderWait.Line.OFFHOOK }, { block })
            r.run()
            assertEquals(block.name, "carrier wait: recorder up but no late start yet: $text; the gate is re-read every second", r.lines[2])
        }
        val ringing = Run({ n -> if (n < 2) CarrierRecorderWait.Line.OFFHOOK else CarrierRecorderWait.Line.RINGING }, { null })
        ringing.run()
        assertEquals("carrier wait: recorder up but no late start yet: the call state reads ringing; the gate is re-read every second", ringing.lines[2])
    }

    @Test
    fun `a gate that cannot be read and a STOP read as their words`() {
        val unreadable = Run({ CarrierRecorderWait.Line.OFFHOOK }, { error("unreadable") })
        unreadable.run()
        assertEquals("carrier wait: recorder up but no late start yet: the late-start gate could not be read; the gate is re-read every second", unreadable.lines[2])
        val stopped = Run({ CarrierRecorderWait.Line.OFFHOOK }, { null }, stopInBringUp = true)
        stopped.run()
        assertEquals("carrier wait: recorder up but no late start yet: a STOP arrived; the gate is re-read every second", stopped.lines[2])
    }

    // ---- the route read ----

    @Test
    fun `the typed route read says what the String read said`() {
        val shapes = listOf(
            null,
            "",
            "capture levels: 2ch\nfinish id=9 state=FINALISED",
            CaptureRoute.direct() + "\ncapture levels: x",
            CaptureRoute.scrcpyDirectUnsupported(),
            CaptureRoute.scrcpyAfterDirectFailure(SecurityException("secret detail")),
            CaptureRoute.scrcpyAfterDirectFailure(IllegalStateException()),
            CaptureRoute.scrcpyAfterDirectFailure(android.system.ErrnoException("open", 13)),
            "path=something new",
            CaptureRoute.direct() + "\n" + CaptureRoute.scrcpyDirectUnsupported(),
        )
        for (shape in shapes) assertEquals(shape.toString(), RouteRead.of(shape), RouteRead.arg(shape).render())
    }

    @Test
    fun `a class name the table lacks reads unrecognised and counted, never its text`() {
        ReportedFailureClasses.resetForTest()
        assertEquals("scrcpy (direct failed: unrecognised (unknown classes seen: 1))", RouteRead.arg("path=scrcpy (direct failed: DanaCohen: x)").render())
        assertEquals("scrcpy (direct failed: unrecognised (unknown classes seen: 2))", RouteRead.arg("path=scrcpy (direct failed: String)").render())
        assertEquals("scrcpy (direct failed: unrecognised (unknown classes seen: 3))", RouteRead.arg("path=scrcpy (direct failed: two words: x)").render())
    }

    // ---- the own-capture hand-over ----

    @Test
    fun `the hand-over's typed lines read as the Strings did`() {
        val name = Arg.recording("call_20261128_101500.webm")
        val n = name.render()
        assertEquals("mic heal: own capture stopped; no session file is known for it, so nothing was marked", SafeLine.of(CallLines.OWN_NO_FILE).render())
        assertEquals("mic heal: own capture stopped; its encoder is still writing $n after 60 s; handed over regardless, the rescue waits until the file is quiet", SafeLine.of(CallLines.OWN_ENCODER_STILL_WRITING, name, Arg.seconds(60)).render())
        assertEquals("mic heal: own capture stopped; its file $n is in waiting storage and was finished there (kept=true); it is saved when a folder is usable", SafeLine.of(CallLines.OWN_WAITING_FINISHED, name, Arg.flag(true)).render())
        assertEquals("mic heal: own capture stopped; its file was handed to the rescue as saved in full (ran on 12 s after its call)", SafeLine.of(CallLines.OWN_HANDED_FULL, Arg.seconds(12)).render())
        assertEquals(
            "mic heal: own capture stopped; its file was handed to the rescue as stopped, not saved in full: a later call is in the call log (the file may span two calls)",
            SafeLine.of(CallLines.OWN_HANDED_NOT_FULL, CallWords.word(CallLines.OWN_WHY_LATER_CALL)).render(),
        )
        assertEquals(
            "mic heal: own capture stopped; its file was handed to the rescue as stopped, not saved in full: the call log could not be read",
            SafeLine.of(CallLines.OWN_HANDED_NOT_FULL, CallWords.word(CallLines.OWN_WHY_LOG_UNREAD)).render(),
        )
    }
}
