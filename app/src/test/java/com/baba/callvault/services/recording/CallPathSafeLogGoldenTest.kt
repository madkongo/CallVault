/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.LogSalt
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy
import com.baba.callvault.system.diagnostics.ProbePath
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.DecisionLines
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #484, batch R1 (design W3-G12B2 §10, §8 "same values, same bytes"): the call path's always-on lines as typed templates.
 * - **Goldens:** every moved line renders the text it had as a String, written out literally here; a helper that mirrors another
 *   file's text (the capture path word, the capture levels) is compared with that file's own output.
 * - **Sink:** the answered-call lines and the long-number lines go through the real writer and file.
 * - **Leaks:** the design's samples reach no line; the useful values do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallPathSafeLogGoldenTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val shared get() = File(context.filesDir, "usb_debugging_events.txt")

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        LogSalt.resetForTest()
    }

    private fun log(): String {
        AlwaysOnWriter.drainForTest()
        return UsbDebuggingEvents.readForReport(context).orEmpty()
    }

    private fun text(t: CallLines, vararg args: Arg) = SafeLine.of(t, *args).render()
    private fun word(t: CallLines) = CallWords.word(t)

    @Test
    fun theAnsweredCallLinesKeepTheirBytesThroughTheRealSink() {
        val head = "call: H3: phone call answered during an app-call recording; "
        CarrierAnswerAbort.signal(context, detectorAbort = { true }, endCoordinator = {})
        CarrierAnswerAbort.signal(context, detectorAbort = null, isRecording = { true }, endCoordinator = {})
        CarrierAnswerAbort.signal(context, detectorAbort = null, isRecording = { false }, endCoordinator = {})
        CarrierAnswerAbort.signal(context, detectorAbort = { false }, isRecording = { true }, endCoordinator = {})
        CarrierAnswerAbort.signal(context, detectorAbort = { false }, isRecording = { false }, endCoordinator = {})
        CarrierAnswerAbort.signal(context, detectorAbort = { null }, isRecording = { true }, endCoordinator = {})
        CarrierAnswerAbort.signal(context, detectorAbort = { error("x") }, endCoordinator = {})
        val written = log()
        listOf(
            "the app call was ended in process by its detector",
            "no detector registered; the app-call recording's stop was begun through its coordinator",
            "no detector registered, and nothing records an app call any more; nothing to end",
            "the detector held no app call; the app-call recording's stop was begun through its coordinator",
            "the detector held no app call, and nothing records an app call any more; nothing to end",
            "the detector's stop was posted to its thread (not on the main thread); not confirmed before the phone call's start",
            "ending the app call FAILED, the phone call's start may find the recorder busy",
        ).forEach { assertTrue("$it in\n$written", written.contains(head + it)) }
    }

    @Test
    fun theEngineAndServiceLinesRenderTheirOldBytes() {
        assertEquals("handoff stop: the encoder never finished and its file does not open; the raw audio is kept (stamp=20261106100000000.ogg dir=in), the call is counted as failed",
            text(CallLines.ENG_RAW_KEPT, Arg.recording("20261106_100000.000+0200_in_Dana Cohen.ogg")))
        assertEquals("handoff stop: the encoder had not finished its file 60 s after the call ended; checking whether it opens", text(CallLines.ENG_HANDOFF_NOT_FINISHED_AFTER, Arg.seconds(60)))
        assertEquals("recorder stop: the file was not confirmed finished within 20 s; checking whether it opens", text(CallLines.ENG_RECORDER_UNCONFIRMED_WAITED, Arg.seconds(20)))
        assertEquals("resilient recording: the end of the call was not saved (1500 ms; the encoder had fallen behind)", text(CallLines.ENG_TAIL_NOT_SAVED, Arg.ms(1500)))
        assertEquals("capture start FAILED: recorder alive but not recording (at 4000ms, bytes=0)", text(CallLines.ENG_CAPTURE_NOT_RECORDING, Arg.ms(4000), Arg.bytes(0)))
        assertEquals("capture start FAILED: recorder alive but not recording (at 4000ms, bytes=?)", text(CallLines.ENG_CAPTURE_NOT_RECORDING_NOBYTES, Arg.ms(4000)))
        assertEquals("call bring-up: app-call mix BROUGHT_UP in 812 ms; the held recorder binder was dead and was dropped first",
            text(CallLines.ENG_BRING_UP_DEAD_BINDER, word(CallLines.ENG_PATH_APP_CALL_MIX), Arg.code(com.baba.callvault.server.CallBringUp.Outcome.BROUGHT_UP), Arg.ms(812)))
        assertEquals("call bring-up: daemon FAST in 5 ms", text(CallLines.ENG_BRING_UP, word(CallLines.ENG_PATH_DAEMON), Arg.code(com.baba.callvault.server.CallBringUp.Outcome.FAST), Arg.ms(5)))
        assertEquals("call start: the recorder came up 7 s into the call; recording from now (late start on the daemon path; resilient recording not re-tried)",
            text(CallLines.ENG_LATE_START, Arg.seconds(7), word(CallLines.ENG_LATE_HOW_DAEMON)))
        assertEquals("carrier wait: the recorder came up after 9 s but the late start was refused", text(CallLines.ENG_CARRIER_WAIT_REFUSED, Arg.seconds(9)))
        assertEquals("call start (handoff): recorder session check NONE -> START in 31ms",
            text(CallLines.ENG_START_SESSION_CHECK, word(CallLines.ENG_PATH_HANDOFF), Arg.code(OrphanSessionPolicy.Action.NONE), Arg.code(OrphanSessionPolicy.StartVerdict.START), Arg.ms(31)))
        assertEquals("call start #4: the capture began after a newer start was accepted; discarding it (R3-M1)", text(CallLines.FGS_START_DISCARD_NEWER_AFTER, CallWords.serial(4)))
        assertEquals("call start #5 is no longer the live start; its error notice and service stop is skipped (R3-M1)",
            text(CallLines.FGS_NOT_LIVE, CallWords.serial(5), word(CallLines.FGS_STEP_ERROR_NOTICE_STOP)))
        assertEquals("#469 start: looks like an app call; hand off (app-call recording=false, detector registered=true, holds an armed call)",
            text(CallLines.FGS_APPCALL_START, word(CallLines.FGS_DECIDED_HAND_OFF), Arg.flag(false), Arg.flag(true), word(CallLines.FGS_HOLDS_ARMED)))
        assertEquals("carrier call ended with no file: capturedNothing=true ran=900ms daemonLost=false neverStarted=true -> notify=true health=false",
            text(CallLines.FGS_NO_FILE, Arg.flag(true), Arg.ms(900), Arg.flag(false), Arg.flag(true), Arg.flag(true), Arg.flag(false)))
        assertEquals("recording empty: 12 MB free, lowAtCallStart=null, daemonLost=false, volume=phone storage (app files; folder on phone) -> STORAGE_FULL",
            text(
                CallLines.FGS_EMPTY_RECORDING,
                Arg.line(SafeLine.of(CallLines.FGS_FREE_MB, Arg.count(12))), CallWords.triState(null), Arg.flag(false),
                Arg.line(SafeLine.of(CallLines.FS_VOLUME_PHONE)), Arg.code(com.baba.callvault.system.storage.FreeSpacePolicy.EmptyCause.STORAGE_FULL),
            ))
        assertEquals("call-log lookup: rows_seen=3 matched=1 duration_s=42 tries=2 -> never connected",
            text(CallLines.FGS_LOG_LOOKUP, Arg.count(3), Arg.count(1), Arg.seconds(42), Arg.count(2), word(CallLines.FGS_LOG_NEVER_CONNECTED)))
        assertEquals("first_call_since_boot=true uptime_at_start_min=3", BootCallMarker.line(true, 3 * 60_000L).render())
    }

    @Test
    fun theAfterCallAndDecisionLinesRenderTheirOldBytes() {
        val shown = Arg.line(SafeLine.of(CallLines.AFTERCALL_SHOWN_MIN_AGO, Arg.count(1440)))
        val verdict = SafeLine.of(CallLines.AFTERCALL_UNANSWERED_VERDICT, shown, Arg.flag(false), Arg.code(AfterCallPolicy.UnansweredAction.NOTHING))
        assertEquals("24-hour check under delete-if-unanswered: question shown 1440 min ago, engaged=false -> NOTHING", verdict.render())
        assertEquals("after-call: 24-hour check under delete-if-unanswered: question shown 1440 min ago, engaged=false -> NOTHING", text(CallLines.AFTERCALL_JOURNAL, Arg.line(verdict)))
        assertEquals("24-hour check under delete-if-unanswered: question never shown, engaged=true -> NOTHING",
            text(CallLines.AFTERCALL_UNANSWERED_VERDICT, word(CallLines.AFTERCALL_NEVER_SHOWN), Arg.flag(true), Arg.code(AfterCallPolicy.UnansweredAction.NOTHING)))
        assertEquals("after-call withdraw: state unknown; question kept (IllegalStateException)", text(CallLines.AFTERCALL_WITHDRAW_UNKNOWN_CLASS, Arg.cls(IllegalStateException())))
        assertEquals("phone call outcome: DISCARDED (too_short: 900 ms under the 3 s minimum) stamp=20261106100000000.ogg dir=in",
            SafeLine.of(DecisionLines.PHONE_OUTCOME_TOO_SHORT, Arg.ms(900), Arg.count(3), Arg.recording("20261106_100000.000+0200_in_Dana Cohen.ogg")).render())
        assertEquals("carrier waiting recording under the minimum duration (900 ms); discarded",
            SafeLine.of(DecisionLines.PHONE_WAITING_UNDER_MINIMUM, Arg.code(ProbePath.carrier), Arg.ms(900)).render())
        assertEquals("VoIP waiting recording under the minimum duration (900 ms); discarded",
            SafeLine.of(DecisionLines.PHONE_WAITING_UNDER_MINIMUM, Arg.code(ProbePath.of("VoIP")), Arg.ms(900)).render())
    }

    @Test
    fun theCapturePathWordIsTheOneCapturePathNameReturnsForEveryFlagCombination() {
        for (mix in listOf(false, true)) for (handoff in listOf(false, true)) for (daemon in listOf(false, true)) for (direct in listOf(false, true)) {
            assertEquals(
                "mix=$mix handoff=$handoff daemon=$daemon direct=$direct",
                CallEndLog.capturePathName(mix, handoff, daemon, direct),
                AudioRecordingEngine.pathWord(mix, handoff, daemon, direct).render(),
            )
        }
    }

    @Test
    fun theCaptureLevelsPartIsTheRecordersOwnLineWithoutItsPrefix() {
        listOf(
            CaptureLevels(2, 61_000, 5, 9),
            CaptureLevels(1, 12_345, 0, -1),
            CaptureLevels(2, 61_000, 5, 9, trailingZeroMs = 4_000),
            CaptureLevels(2, 61_000, 5, 9, recoveredZeroMs = 2_500),
            CaptureLevels(2, 61_000, 5, 9, trailingZeroMs = 0, recoveredZeroMs = 500),
        ).forEach { assertEquals(it.line().removePrefix(CaptureLevels.PREFIX).trim(), CaptureLevelsLine.of(it).render()) }
    }

    @Test
    fun theLongNumbersOfTheCallPathSurviveTheRealSink() {
        val levels = CaptureLevels(2, 3_600_000, 5, 9, trailingZeroMs = 4_000_000, recoveredZeroMs = 1_234_567)
        CallEndLog.record(context, SafeLine.of(CallLines.ENG_CAPTURE_NOT_RECORDING, Arg.ms(4_000), Arg.bytes(5_242_880)))
        CallEndLog.record(context, SafeLine.of(CallLines.FGS_LEVELS_LINE, Arg.recording("20261106_100000.000+0200_in.ogg"), Arg.line(CaptureLevelsLine.of(levels)), Arg.code(CallAudioRoute.PHONE), Arg.flag(true), word(CallLines.MIC_ACCESS_NOT_OFF), word(CallLines.WORD_EMPTY)))
        CallEndLog.record(context, SafeLine.of(CallLines.FS_IN_CALL, Arg.seq(3), Arg.line(SafeLine.of(CallLines.MB_VALUE, Arg.count(1_500))), Arg.count(120), Arg.count(0), Arg.count(2)))
        val written = log()
        assertTrue(written, written.contains("bytes=5242880"))
        assertTrue(written, written.contains("ch=2 ms=3600000 p0=5 p1=9 tail0=4000000 gap0=1234567"))
        assertTrue(written, written.contains("min=1500 MB ticks=120"))
        assertFalse(written, written.contains("PHONE_REDACTED"))
    }

    @Test
    fun theDesignsLeakSamplesNeverReachTheCallPathLines() {
        val samples = listOf("20261106_100000.000+0200_in_Dana Cohen.ogg", "Dr.Cohen", "20261106_100000.000+0200_voip-DanaBank.ogg", "a.Levi")
        for (s in samples) {
            CallEndLog.record(context, SafeLine.of(CallLines.ENG_RAW_KEPT_NOT_MOVED, Arg.recording(s)))
            CallEndLog.record(context, SafeLine.of(CallLines.FGS_CUT_SHORT, Arg.count(3), Arg.recording(s)))
            CallEndLog.record(context, SafeLine.of(CallLines.FGS_LEVELS_NOT_MEASURED, Arg.recording(s)))
        }
        CallEndLog.record(
            context,
            SafeLine.of(CallLines.FGS_LEVELS_NO_SOUND_TAIL, Arg.line(SafeLine.of(CallLines.OTHER_REC_LIST, Arg.list(listOf(Arg.pkg("com.bank.app"), Arg.pkg("com.whatsapp")), ListSep.COMMA_TIGHT))), Arg.line(BootCallMarker.line(true, 60_000))),
        )
        val written = log()
        listOf("Dana", "Cohen", "Levi", "DanaBank", "bank").forEach { assertFalse("$it in $written", written.contains(it, ignoreCase = true)) }
        assertTrue(written, written.contains("stamp=20261106100000000.ogg dir=in"))
        assertTrue(written, written.contains("pkg:k:"))
        assertTrue(written, written.contains("com.whatsapp"))
    }
}
