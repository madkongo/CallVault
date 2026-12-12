/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G03-A (BabApps #255, #450, N2-008, N2-032) hunt rows that are about WHERE code runs. The behaviour is tested through the
 * real classes elsewhere (VoipStartEffectsTest, VoipIdentityReaderTest, VoipStartRunTest); this pins the wiring that a
 * later edit could quietly undo: no identity, caller or contacts read on the detector's main thread or inside the
 * coordinator's locked start, and no main-thread ignore check with a cold re-check left behind.
 */
class VoipStartPathGuardTest {

    private fun src(name: String): String =
        listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .resolve("com/baba/callvault/services/recording/$name").readText()

    /** The body of `fun <name>(` up to its matching closing brace. */
    private fun body(source: String, name: String): String {
        val at = source.indexOf("fun $name(")
        require(at >= 0) { "no fun $name" }
        val open = source.indexOf('{', source.indexOf(')', at))
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return source.substring(open, i + 1) } }
        }
        error("unbalanced $name")
    }

    private val identityReads = listOf(
        "voipCallCandidates", "voipCallAppUid", "voipCallerName", "resolveCallPackage", "VoipIdentityReader",
        "VoipIgnoredCallers", "isCurrentCallerIgnored", "currentCallAppLabel",
    )

    @Test fun `the detector never reads an identity, a caller or the ignore list itself`() {
        val detector = src("VoipCallDetector.kt")
        for (r in identityReads) assertFalse("VoipCallDetector calls $r on its main thread", detector.contains(r))
        assertFalse("the detector no longer starts a recording directly", detector.contains("VoipRecordingCoordinator.onCallStarted("))
    }

    @Test fun `the locked start reads nothing about the call's identity or caller`() {
        val start = body(src("VoipRecordingCoordinator.kt"), "onCallStarted")
        for (r in identityReads) assertFalse("onCallStarted calls $r under the coordinator's lock", start.contains(r))
    }

    @Test fun `the start is decided on the worker and checks the episode under the lock`() {
        val start = body(src("VoipRecordingCoordinator.kt"), "onCallStarted")
        assertTrue(start.contains("start.isLive()"))
        assertTrue(start.contains("ENDED_BEFORE_START"))
        assertTrue(src("VoipCallDetector.kt").contains("VoipStartRun("))
    }

    @Test fun `no main-thread ignore check and no cold re-check remain`() {
        val coordinator = src("VoipRecordingCoordinator.kt")
        assertFalse(coordinator.contains("recheckColdIgnore"))
        assertFalse(coordinator.contains("VoipIgnoredCallers.check("))
        assertTrue("the caller's first check after the capture opened writes IGNORED_AT_START", coordinator.contains("IGNORED_AT_START"))
    }

    @Test fun `a manual start is never discarded by the identity job`() {
        val coordinator = src("VoipRecordingCoordinator.kt")
        assertTrue(coordinator.contains("VoipIdentityJob(") && body(coordinator, "runIdentityJob").contains("manual"))
    }

    @Test fun `no late act of a job can reach the next call`() {
        val coordinator = src("VoipRecordingCoordinator.kt")
        for (fn in listOf("onSwitchedOffAppFoundLate", "onIdentityRelabel", "onCallerIgnored")) {
            assertTrue("$fn checks the session it belongs to", body(coordinator, fn).contains("pending !== call"))
        }
    }

    @Test fun `the identity job reads on its own slot, never the start read's (A1-4)`() {
        val job = body(src("VoipRecordingCoordinator.kt"), "runIdentityJob")
        assertTrue(job.contains("VoipIdentityReader.JOB_SLOT"))
        assertTrue(src("VoipIdentityReader.kt").contains("JOB_SLOT = BoundedName.VOIP_CANDIDATES_JOB"))
    }

    @Test fun `a start that found no recorder registers through the race-safe hand-over (M2)`() {
        assertTrue(body(src("VoipRecordingCoordinator.kt"), "startFromWorker").contains("VoipStartRecovery.register("))
    }

    @Test fun `a refused start reads the refusal reason and never keeps a file (A1-1)`() {
        val start = body(src("VoipRecordingCoordinator.kt"), "onCallStarted")
        assertTrue(start.contains("StartRefusals.isTooLateFor("))
        assertTrue(start.contains("STARTED_TOO_LATE"))
    }

    @Test fun `the start re-checks its episode right before the capture opens, so an abandoned retry opens nothing (Kotlin LOW)`() {
        val start = body(src("VoipRecordingCoordinator.kt"), "onCallStarted")
        // G02-E (BabApps #432): the binder start goes through RecorderStart.voip, which picks startVoipRecording2 (journal) or
        // startVoipRecording by recorderApiLevel; either is "the capture opens".
        val open = listOf("service.startVoipRecording(", "RecorderStart.voip(service").map { start.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1
        assertTrue("no binder start (service.startVoipRecording / RecorderStart.voip) in onCallStarted", open > 0)
        val lastCheck = start.lastIndexOf("start.isLive()", open)
        assertTrue("an isLive check just before the binder start", lastCheck > start.indexOf("WaitingRecordings.chooseOutput"))
    }
}
