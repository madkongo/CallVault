/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.call.CarrierDecision
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.services.call.LateRuleSkip
import com.baba.callvault.services.call.NumberEvidence
import com.baba.callvault.services.call.RuleInputs
import com.baba.callvault.system.battery.BatteryAllowList
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.templates.SessionLines
import com.baba.callvault.utils.safelog.templates.SystemLines
import com.baba.callvault.utils.safelog.templates.UiLines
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
 * BabApps #484, batch D2 (design W3-G12B2 §7.2, §9): the call-session, battery, health, interop, phone, ui and utils lines as typed
 * templates.
 * - **Goldens:** each moved line renders the bytes it had as a String, written out literally here. The few that changed on purpose
 *   say so in their test (the phone profile line, the mic toggle's shell answer).
 * - **Sink level:** a line with a long number goes through the real writer, whose redactor reads 7 digits as a phone number.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class D2SafeLogGoldenTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
        File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
    }

    private fun word(t: LogTemplateLike) = Arg.line(SafeLine.of(t))

    @Test
    fun theCallSessionLinesRenderTheirOldBytes() {
        assertEquals("orphan check scheduled for +3 s", SafeLine.of(SessionLines.ORPHAN_CHECK_SCHEDULED, Arg.seconds(3)).render())
        assertEquals("orphan check running (late by 61000 ms)", SafeLine.of(SessionLines.ORPHAN_CHECK_RUNNING, Arg.ms(61_000)).render())
        assertEquals("call end check queued in 20 s (a recording may be orphaned)", SafeLine.of(SessionLines.CALL_END_CHECK_QUEUED, Arg.seconds(20)).render())
        assertEquals("number: known", SafeLine.of(SessionLines.NUMBER_KIND, Arg.line(NumberEvidence.Known("+972500000000").line)).render())
        assertEquals("number: unknown(not_yet)", SafeLine.of(SessionLines.NUMBER_KIND, Arg.line(NumberEvidence.Unknown(NumberEvidence.Why.NOT_YET).line)).render())
        assertEquals("rule skip ignore-contacts: quiet standby", SafeLine.of(SessionLines.RULE_SKIP_QUIET_STANDBY, CarrierDecision.Rule.wordArg("ignore-contacts")).render())
        assertEquals("late rule skip record-only-selected: waits for the stop-path read (G02)", LateRuleSkip.waitingLine("record-only-selected").render())
        assertEquals(
            "M6: the call's start was not handled by the recording service within 3000 ms; sent once more (taken)",
            SafeLine.of(SessionLines.START_UNHANDLED_RESENT, Arg.ms(3_000), word(SessionLines.WORD_TAKEN)).render(),
        )
        assertEquals(
            "record from answer: started after 4 polls: call answered (state=null, elapsed=1200 ms)",
            SafeLine.of(
                SessionLines.RECORD_FROM_ANSWER, Arg.count(4), Arg.line(SafeLine.of(com.baba.callvault.services.call.AnswerWait.StartWhy.ANSWERED.line)),
                word(SessionLines.WORD_NULL), Arg.ms(1_200),
            ).render(),
        )
        assertEquals("number: broadcast proven for this call (RINGING)", SafeLine.of(SessionLines.BROADCAST_PROVEN, word(SessionLines.STATE_RINGING)).render())
        assertEquals("rule ignore-contacts=ALL not applied: no contacts permission", SafeLine.of(RuleInputs.Missing.CONTACTS.word).render())
        assertEquals("Q53: keepAlive=not-running batteryExempt=false sdk=34: Home asks for the battery exemption", ForegroundStartGuard.describeSetup(34).render())
        assertTrue(SafeLine.of(SessionLines.SESSION_UNEXPECTED_FAILURE, Arg.failure(IllegalStateException("x"))).render().startsWith("call session: unexpected failure in call session, the app was kept running: IllegalStateException"))
    }

    @Test
    fun everyStartReasonWordIsTheTextTheEnumPrintedBefore() {
        com.baba.callvault.services.call.AnswerWait.StartWhy.entries.forEach { assertEquals(it.toString(), SafeLine.of(it.line).render()) }
        BatteryAllowList.Reason.entries.filter { it != BatteryAllowList.Reason.GAVE_UP }.forEach { assertTrue(SafeLine.of(it.line).render().isNotBlank()) }
    }

    @Test
    fun theBatteryAndHealthAndInteropLinesRenderTheirOldBytes() {
        val reason = BatteryAllowList.Decision(BatteryAllowList.Action.NONE, BatteryAllowList.Reason.GAVE_UP).reasonLine
        assertEquals("gave up after 3 failed writes", reason.render())
        assertEquals(
            "battery allow-list: not applied (gave up after 3 failed writes) exempt=?",
            SafeLine.of(SystemLines.BATT_NOT_APPLIED, Arg.line(reason), word(SystemLines.WORD_UNKNOWN)).render(),
        )
        assertEquals(
            "Microphone access toggle: on (keep-alive tick)",
            SafeLine.of(SystemLines.MIC_TOGGLE_ON, word(SystemLines.MIC_R_KEEPALIVE)).render(),
        )
        assertEquals("text sidecar marks: 2 to-do(s) pending at start; check queued", SafeLine.of(SystemLines.SM_PENDING, Arg.count(2)).render())
        assertEquals("text sidecar marks: check retries (folders unread); 3 to-do(s) kept", SafeLine.of(SystemLines.SM_RETRIES, word(SystemLines.SM_W_FOLDERS_UNREAD), Arg.count(3)).render())
        assertEquals("text sidecar refresh: 5 pending, 1 failed", SafeLine.of(SystemLines.TR_PENDING_FAILED, Arg.count(5), Arg.count(1)).render())
        assertEquals("journal: off reason=IOException; the recording goes on without it", SafeLine.of(SystemLines.JRN_OFF, Arg.failure(java.io.IOException("secret path"))).render())
        assertEquals(
            "recorder-down alert SHOWN source=BOOT cause=UNREADABLE posted=true",
            SafeLine.of(SystemLines.ALERT_SHOWN, Arg.code(com.baba.callvault.services.recording.DownSource.BOOT), word(SystemLines.WORD_UNREADABLE), Arg.flag(true)).render(),
        )
    }

    @Test
    fun theUiAndUtilsLinesRenderTheirOldBytes() {
        assertEquals("after-call overlay: back callback refused (SecurityException); key path only", SafeLine.of(UiLines.OVERLAY_BACK_REFUSED, Arg.cls(SecurityException("x"))).render())
        assertEquals("off-wifi toggle: transition threw (IllegalStateException)", SafeLine.of(UiLines.TOGGLE_THREW, Arg.cls(IllegalStateException("m"))).render())
        assertEquals(
            "number data warm failed 3 times (OutOfMemoryError); app-call ignore checks stay unsure and record; 2 re-checks dropped",
            SafeLine.of(UiLines.NUMBERDATA_GAVE_UP, Arg.count(3), Arg.cls(OutOfMemoryError()), Arg.count(2)).render(),
        )
    }

    @Test
    fun aKnownCallerReasonReadsItsWordAndAnUnlistedOneReadsAKeyAndALength() {
        val known = com.baba.callvault.system.health.MicPrivacy.KNOWN_REASONS
        assertEquals(SystemLines.MIC_R_HOME_SHOWN, known["Home shown"])
        assertEquals(null, known["something else"])
        // Never a shared bucket word: an unlisted reason is a salted key of it and its length.
        val line = com.baba.callvault.system.health.MicPrivacy.reasonLine("something else").render()
        assertTrue(line, Regex("a reason that is not listed, key=k:[0-9a-f]{16} length=14").matches(line))
        assertFalse(line, line.contains("something") || line.contains("another reason"))
    }

    @Test
    fun theMicToggleShellAnswerIsASkeletonNeverTheRawText() {
        // Foreign text: an unknown word reads as a placeholder; the phone number and the path never reach the line.
        val line = SafeLine.of(SystemLines.MIC_TOGGLE_UNREADABLE, word(SystemLines.MIC_R_HOME_SHOWN), Arg.skeleton("Dana 0544557278 /sdcard/Dana/rec.ogg")).render()
        assertTrue(line, line.startsWith("Microphone access toggle: unreadable (Home shown), the shell said: "))
        listOf("Dana", "0544557278", "/sdcard").forEach { assertFalse("$it in $line", line.contains(it)) }
    }

    @Test
    fun theRuleChangeTimeSurvivesTheWriter() {
        val profile = com.baba.callvault.system.phone.PhoneProfile.UNKNOWN.copy(hibernation = com.baba.callvault.system.phone.Tri.YES)
        com.baba.callvault.system.phone.PhoneProfileReport.changeLines(profile.hash(), emptySet(), profile, 1_760_000_000_000L)
            .forEach { UsbDebuggingEvents.record(context, it) }
        AlwaysOnWriter.drainForTest()
        val written = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(written, written.contains("rules: Q54 on changedAt=1760000000000"))
        assertFalse(written, written.contains("REDACTED") || written.contains("PHONE"))
    }

    @Test
    fun theLongNumbersOfTheD2LinesSurviveTheWriter() {
        CallEndLog.record(context, SafeLine.of(SessionLines.ORPHAN_CHECK_RUNNING, Arg.ms(1_234_567)))
        CallEndLog.record(context, SafeLine.of(SessionLines.START_UNHANDLED_RESENT, Arg.ms(3_000), word(SessionLines.WORD_REFUSED)))
        CallEndLog.record(
            context,
            SafeLine.of(
                UiLines.NUMBERDATA_WARM, Arg.count(123_456), Arg.count(12), Arg.ms(2_345_678), Arg.ms(3_456_789),
                Arg.count(4_567_890), Arg.count(1), Arg.region("none"),
            ),
        )
        AlwaysOnWriter.drainForTest()
        val written = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(written, written.contains("late by 1234567 ms"))
        assertTrue(written, written.contains("touched=123456 listed=12 cpu=2345678ms wall=3456789ms heap~4567890KB try=1 region=none"))
        assertFalse(written, written.contains("REDACTED") || written.contains("PHONE"))
    }
}

private typealias LogTemplateLike = com.baba.callvault.utils.safelog.templates.LogTemplate
