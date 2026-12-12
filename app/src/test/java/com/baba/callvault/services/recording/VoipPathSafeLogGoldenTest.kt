/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.AppCallHandOff.NotProvenWhy
import com.baba.callvault.services.recording.AppCallHandOff.Outcome
import com.baba.callvault.services.recording.AppCallHandOff.Proof
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #484 R2 (BabApps #484): the app-call path's always-on lines are typed, and each one renders the bytes the String form wrote.
 * The legacy formatters are written out here in full (the old code, verbatim), so a template that drifts fails against them.
 * The sink-level tests go through the real writer and file, because the report's redactor takes a bare run of seven digits for a
 * phone number: every long number must carry its unit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipPathSafeLogGoldenTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")
    private val decisions get() = File(app.filesDir, "call_decisions.txt")

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        decisions.delete()
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        decisions.delete()
    }

    private fun bodies(file: File): List<String> {
        AlwaysOnWriter.drainForTest()
        return file.takeIf { it.exists() }?.readLines().orEmpty().map { it.replace(Regex("""^\S+ \S+@\d+ """), "") }
    }

    // ---- The outcome line, every reason ----

    /** The old `VoipOutcome.line`, verbatim. */
    private fun legacyOutcome(reason: VoipOutcome.Reason, recordedMs: Long?, sizeBytes: Long?, app: String?): String =
        "app call outcome: ${reason.kind.word} (${reason.name.lowercase()}: ${reason.why}) " +
            "recorded=${recordedMs?.let { "$it ms" } ?: "?"} size=${sizeBytes?.let { "$it bytes" } ?: "?"}" +
            if (reason in setOf(
                    VoipOutcome.Reason.APP_SWITCHED_OFF, VoipOutcome.Reason.APP_SWITCHED_OFF_LATE, VoipOutcome.Reason.CALLER_IGNORED,
                    VoipOutcome.Reason.IGNORED_AT_START, VoipOutcome.Reason.SAVED, VoipOutcome.Reason.SAVED_UNCHECKED,
                    VoipOutcome.Reason.STARTED_TOO_LATE,
                )
            ) " app=${app ?: "?"}" else ""

    @Test
    fun `every outcome reason renders the bytes the String form wrote, with and without values`() {
        for (reason in VoipOutcome.Reason.entries) {
            for ((ms, bytes) in listOf<Pair<Long?, Long?>>(null to null, 61_000L to 1_234L, 0L to 0L)) {
                // The calling app is one of the known ones, which print by name.
                val typed = VoipOutcome.safeLine(reason, ms, bytes, "com.whatsapp").render()
                assertEquals(reason.name, legacyOutcome(reason, ms, bytes, "com.whatsapp"), typed)
                assertEquals(reason.name, typed, VoipOutcome.line(reason, ms, bytes, "com.whatsapp"))
            }
            assertEquals(reason.name, legacyOutcome(reason, null, null, null), VoipOutcome.safeLine(reason, null, null, null).render())
        }
    }

    @Test
    fun `an unknown calling app is a salted key, never its package name`() {
        val line = VoipOutcome.safeLine(VoipOutcome.Reason.APP_SWITCHED_OFF, null, null, "com.bank.secret").render()
        assertFalse(line, line.contains("bank"))
        assertTrue(line, line.contains("app=pkg:") || line.contains("app=<pkg>"))
    }

    @Test
    fun `the outcome line keeps its long numbers through the real sink, because each carries its unit`() {
        CallEndLog.decision(app, VoipOutcome.safeLine(VoipOutcome.Reason.SAVED, 3_061_000L, 11_700_000L, "com.whatsapp"))
        val expected = "app call outcome: SAVED (saved: published to the recordings folder) recorded=3061000 ms size=11700000 bytes app=com.whatsapp"
        assertEquals(listOf("call: $expected"), bodies(shared))
        assertEquals(listOf(expected), bodies(decisions))
    }

    // ---- The hand-off lines ----

    @Test
    fun `the hand-off lines render the bytes the old when-expression wrote`() {
        assertEquals(
            "#469 handed to VoIP recorder (recording after 120 ms); phone-call service stands down",
            AppCallHandOff.line(Outcome.Proven(120, Proof.RECORDING)).render(),
        )
        assertEquals(
            "#469 handed to VoIP recorder (excluded by the user's rule after 5 ms); phone-call service stands down",
            AppCallHandOff.line(Outcome.Proven(5, Proof.EXCLUDED_BY_RULE)).render(),
        )
        assertEquals(
            "#469 hand-off: the call ended after 900 ms, before the app-call recorder took it",
            AppCallHandOff.line(Outcome.Stopped(900)).render(),
        )
        for (why in NotProvenWhy.entries) {
            assertEquals(
                "#469 hand-off not proven: ${why.text}; no phone-call capture of an app call (both sides or nothing); " +
                    "whether the user is told is decided when the call ends",
                AppCallHandOff.line(Outcome.NotProven(why)).render(),
            )
        }
    }

    @Test
    fun `every proof and cause word is the text the enum carries`() {
        for (p in Proof.entries) assertEquals(p.text, SafeLine.of(AppCallHandOff.proofTemplate(p)).render())
        for (w in NotProvenWhy.entries) assertEquals(w.text, SafeLine.of(AppCallHandOff.whyTemplate(w)).render())
    }

    // ---- The detector's audio probe and owners lines ----

    @Test
    fun `the typed audio probe line equals the String describe for every mode and player list`() {
        val modes = listOf(
            AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_CALL_SCREENING, 99,
        )
        for (mode in modes) for (kinds in listOf(emptyList(), listOf("2:0"), listOf("1:2", "2:0"))) {
            val snap = VoipEndProbe.Snapshot(mode, voiceCallPlayers = 1, playerKinds = kinds, voiceCommRecorders = 2)
            assertEquals("mode $mode kinds $kinds", VoipEndProbe.describe(snap), VoipEndProbe.line(snap).render())
        }
    }

    private val lineStanding: (String) -> com.baba.callvault.data.voip.VoipCallApps.Standing = {
        if (it == "jp.naver.line.android") com.baba.callvault.data.voip.VoipCallApps.Standing.UNGATED else com.baba.callvault.data.voip.VoipCallApps.Standing.NONE
    }

    @Test
    fun `the typed owners line equals the String describe for known apps, with and without a match`() {
        val owners = VoipNormalModePolicy.Owners(
            players = listOf(VoipNormalModePolicy.Player(10100, "USAGE_VOICE_COMMUNICATION", "CONTENT_TYPE_SPEECH")),
            recorders = listOf(VoipNormalModePolicy.Recorder(10100, "jp.naver.line.android", "VOICE_COMMUNICATION")),
        )
        for ((players, recorders) in listOf(
            setOf("jp.naver.line.android") to setOf("jp.naver.line.android"),
            setOf("com.whatsapp") to setOf("com.whatsapp", "com.google.android.apps.tachyon"),
            emptySet<String>() to emptySet(),
        )) {
            val old = VoipNormalModePolicy.describe(owners, players, recorders, lineStanding)
            val typed = VoipNormalModePolicy.ownersLine(owners, players, recorders, lineStanding).render()
            // The only differences are the placeholders for a usage and a source the install has no vocabulary for.
            assertTrue(old, old.contains("allowList="))
            assertEquals(old.substringAfter("allowList="), typed.substringAfter("allowList="))
            assertEquals(old.substringAfter("owners=").substringBefore(" recordings="), typed.substringAfter("owners=").substringBefore(" recordings="))
        }
    }

    @Test
    fun `the typed judge gate admits and repeats exactly as the String gate does`() {
        val strings = VoipNormalModePolicy.JudgeLogGate()
        val typed = VoipNormalModePolicy.JudgeLogGate()
        val line = SafeLine.of(VoipLines.DET_OWNERS_UNKNOWN)
        repeat(300) {
            assertEquals(strings.admit(line.render()), typed.admit(line)?.render())
        }
        val other = SafeLine.of(VoipLines.DET_DROP_NEW_CALL)
        assertEquals(strings.admit(other.render()), typed.admit(other)?.render())
    }

    // ---- The start, identity and death lines ----

    @Test
    fun `the identity read's summary line equals the summary text`() {
        val answer = CallCandidatesAnswer.parse(
            "v1;cap=10100:VC:false,10200:MIC:null;play=10100;mode=10100;tel=com.whatsapp;filtered=0;ms=5",
        )
        val verdict = CallAppIdentity.decide(answer, { uid -> if (uid == 10100) CallAppIdentity.UidApp.Pkg("com.whatsapp") else CallAppIdentity.UidApp.Unknown }, emptySet())
        assertEquals(verdict.summary, verdict.summaryLine!!.render())
        assertEquals("no read -> UNKNOWN", CallAppIdentity.UNKNOWN_VERDICT.summaryLine!!.render())
        assertEquals(CallAppIdentity.UNKNOWN_VERDICT.summary, CallAppIdentity.UNKNOWN_VERDICT.summaryLine!!.render())
    }

    @Test
    fun `the recorder death line renders the bytes the String form wrote`() {
        for ((died, wall, bytes, encoded) in listOf(
            listOf<Long?>(1500L, 4000L, 20_000L, 3900L), listOf<Long?>(null, null, null, null), listOf<Long?>(0L, 0L, 0L, 0L),
        )) {
            val legacy = "app call: the recorder died during the app call, ${died?.let { "$it ms after the start" } ?: "at an unknown time"}; " +
                "the recording is cut where it died (an app call cannot be continued) and the far side is not judged; " +
                "recorded(wall)=${wall ?: "?"} ms file=${bytes?.let { "$it bytes" } ?: "?"} encoded=${encoded?.let { "$it ms" } ?: "unmeasured"}"
            assertEquals(legacy, VoipDaemonContinuity.deathSafeLine(died, wall, bytes, encoded).render())
            assertEquals(legacy, VoipDaemonContinuity.deathLine(died, wall, bytes, encoded))
        }
    }

    @Test
    fun `the start timing line equals the String form`() {
        assertEquals(VoipStartTiming.line(120, 40), VoipStartTiming.safeLine(120, 40).render())
        assertEquals(VoipStartTiming.line(-5, -1), VoipStartTiming.safeLine(-5, -1).render())
    }

    @Test
    fun `the answer hold lines keep their words`() {
        assertEquals("answered", SafeLine.of(VoipLines.HOLD_HOST_ANSWERED).render())
        assertEquals("code 7", SafeLine.of(VoipLines.HOLD_HOST_CODE, Arg.status(7)).render())
        assertEquals(
            "app call answer hold: released after 3 polls: call answered (1500ms, max poll 340ms, normal-mode=false)",
            SafeLine.of(VoipLines.HOLD_RELEASED, Arg.count(3), Arg.line(SafeLine.of(VoipLines.HOLD_WHY_ANSWERED)), Arg.ms(1500), Arg.ms(340), Arg.flag(false)).render(),
        )
    }

    @Test
    fun `a start trigger is one of the five words, and anything else reads a question mark`() {
        assertEquals("start", startTriggerArg(VoipStartEffects.TRIGGER_START).render())
        assertEquals("skip reversed", startTriggerArg(VoipStartEffects.TRIGGER_REVERSED).render())
        assertEquals("record tap", startTriggerArg(VoipStartEffects.TRIGGER_RECORD_TAP).render())
        assertEquals("recorder reconnect", startTriggerArg(VoipStartEffects.TRIGGER_RECONNECT).render())
        assertEquals("new player", startTriggerArg(VoipStartEffects.TRIGGER_NEW_PLAYER).render())
        assertEquals("?", startTriggerArg("something else").render())
    }
}
