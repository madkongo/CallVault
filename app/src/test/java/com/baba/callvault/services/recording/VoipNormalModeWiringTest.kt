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
import com.baba.callvault.data.voip.VoipAnswerSignal
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.data.voip.VoipCallApps.Standing
import com.baba.callvault.services.recording.VoipAnswerHold.Plan
import com.baba.callvault.services.recording.VoipNormalModePolicy.TelecomReading
import com.baba.callvault.services.recording.VoipNormalModePolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G03-C round 1 (review: no RED, source-text wiring). The detector's judge, the evidence the owners lookup builds, the
 * coordinator's hold choice and the seen-app note, each driven as behaviour. The two call sites that remain text checks
 * (detector passes `evidence`, coordinator asks `VoipAnswerHold.plan`) are mutation-proved in the round report.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipNormalModeWiringTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val meet = "com.google.android.apps.tachyon"
    private val line = "jp.naver.line.android"
    private val declared: (String) -> Standing = { Standing.TELECOM_ONLY }

    @Before fun clear() {
        VoipAnswerSignal.clearForTest(app)
        VoipCallApps.clearForTest(app)
    }

    private fun judge(pkg: String, evidence: VoipNormalModeEvidence?) = VoipNormalModePolicy.judge(
        AudioManager.MODE_NORMAL, false, false, setOf(pkg), setOf(pkg), VoipNormalModePolicy.HOLD_MS, evidence,
    )

    // Scenario 1: a declared app with and without a live Telecom call.
    @Test fun `a voice room of a declaring app starts nothing and a live Telecom call starts it`() {
        assertEquals(Verdict.NO_TELECOM_CALL, judge(meet, VoipNormalModeEvidence(declared, TelecomReading.Empty)))
        assertEquals(Verdict.NO_TELECOM_CALL, judge(meet, VoipNormalModeEvidence(declared, TelecomReading.Live(setOf("com.other")))))
        assertEquals(Verdict.START, judge(meet, VoipNormalModeEvidence(declared, TelecomReading.Live(setOf(meet)))))
    }

    @Test fun `a judge without evidence starts nothing`() {
        assertEquals(Verdict.NOT_ON_ALLOW_LIST, judge(meet, null))
        assertEquals(Verdict.NOT_ON_ALLOW_LIST, judge(line, null))
    }

    // Scenario 2: LINE needs no Telecom call.
    @Test fun `LINE starts from its ring with no Telecom word`() {
        val ungated = VoipNormalModeEvidence({ Standing.UNGATED }, TelecomReading.NotNeeded)
        assertEquals(Verdict.START, judge(line, ungated))
    }

    @Test fun `Telecom is asked only by a judge and only for a declared owner`() {
        var asked = 0
        val read = { asked++; TelecomReading.Empty }
        val pair = setOf(meet)
        assertEquals(TelecomReading.Empty, VoipNormalModeEvidence.assemble(pair, declared, judge = true, readTelecom = read).telecom)
        assertEquals(1, asked)
        assertEquals(TelecomReading.NotNeeded, VoipNormalModeEvidence.assemble(pair, declared, judge = false, readTelecom = read).telecom)
        assertEquals(TelecomReading.NotNeeded, VoipNormalModeEvidence.assemble(setOf(line), { Standing.UNGATED }, judge = true, readTelecom = read).telecom)
        assertEquals(TelecomReading.NotNeeded, VoipNormalModeEvidence.assemble(setOf("x"), { Standing.NONE }, judge = true, readTelecom = read).telecom)
        assertEquals("no other call reads Telecom", 1, asked)
    }

    @Test fun `the evidence an owners lookup assembles decides the verdict end to end`() {
        val empty = VoipNormalModeEvidence.assemble(setOf(meet), declared, judge = true) { TelecomReading.Empty }
        assertEquals(Verdict.NO_TELECOM_CALL, judge(meet, empty))
        val live = VoipNormalModeEvidence.assemble(setOf(meet), declared, judge = true) { TelecomReading.Live(setOf(meet)) }
        assertEquals(Verdict.START, judge(meet, live))
    }

    // The coordinator's hold choice reads the durable proof itself.
    @Test fun `a proven normal-mode app is held and an unproven one is recorded from the ring and watched`() {
        assertEquals(Plan.LEARN, VoipAnswerHold.plan(app, true, line, viaNormalMode = true))
        assertTrue(VoipAnswerSignal.learn(app, line))
        assertEquals(Plan.HOLD, VoipAnswerHold.plan(app, true, line, viaNormalMode = true))
        assertEquals("another app has no proof", Plan.LEARN, VoipAnswerHold.plan(app, true, meet, viaNormalMode = true))
    }

    @Test fun `the hold plan is none when the setting is off or no app is known, and a mode-recognised call is held without proof`() {
        assertEquals(Plan.NONE, VoipAnswerHold.plan(app, false, line, viaNormalMode = true))
        assertEquals(Plan.NONE, VoipAnswerHold.plan(app, true, null, viaNormalMode = true))
        assertEquals(Plan.HOLD, VoipAnswerHold.plan(app, true, "com.whatsapp", viaNormalMode = false))
    }

    // Design 4.1 rule 2: a confirmed IN_COMMUNICATION call marks its app seen.
    @Test fun `only a confirmed identity of a mode-recognised call is noted as seen`() {
        assertEquals("com.discord", VoipCallApps.seenCandidate(viaNormalMode = false, confirmed = true, pkg = "com.discord"))
        assertNull(VoipCallApps.seenCandidate(viaNormalMode = true, confirmed = true, pkg = "com.discord"))
        assertNull(VoipCallApps.seenCandidate(viaNormalMode = false, confirmed = false, pkg = "com.discord"))
        assertNull(VoipCallApps.seenCandidate(viaNormalMode = false, confirmed = true, pkg = null))
    }

    private fun source(name: String): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return File(root, "com/baba/callvault/services/recording/$name").readText()
    }

    @Test fun `the call sites hand the evidence, the plan and the seen note on`() {
        val detector = source("VoipCallDetector.kt")
        assertTrue("the lookup thread reads the evidence (moved out of the detector, BabApps #579)", source("VoipJudgeLookup.kt").contains("VoipNormalModeEvidence.read("))
        assertTrue(detector.contains("judgeNormalCandidate(a.players, a.recorders, a.evidence, a.note, tag)"))
        assertTrue(detector.contains("            evidence = evidence,"))
        val coordinator = source("VoipRecordingCoordinator.kt")
        assertTrue(coordinator.contains("VoipAnswerHold.plan(context, prefs.isRecordFromAnswerEnabled(), callPackage, viaNormalMode)"))
        assertTrue(coordinator.contains("answerPlan == VoipAnswerHold.Plan.LEARN"))
        assertTrue(coordinator.contains("noteSeen(context, VoipCallApps.seenCandidate(viaNormalMode, verdict.identity.kind == CallAppIdentity.Kind.CONFIRMED, callPackage))"))
        assertTrue(coordinator.contains("VoipCallApps.seenCandidate(startedViaNormalMode, confirmed = true, pkg = pkg)"))
        assertFalse(coordinator.contains("answerSignalProven"))
    }
}
