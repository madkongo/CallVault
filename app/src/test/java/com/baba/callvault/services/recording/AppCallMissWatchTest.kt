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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.AppCallMissWatch.Verdict
import com.baba.callvault.services.recording.VoipArmState.Marks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #469, review M1: the "app call not recorded" notice is decided at the call's END, from what the app-call path did at any
 * time during the call, never at the end of the hand-off's 3 s wait. The four branches of the brief, plus the guards around them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallMissWatchTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var told = 0
    private val voiceCall = listOf(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
    private val repeating = mutableListOf<Runnable>()
    private var cancelled = 0
    private var now = 1_000L
    private val none = Marks(null, null, null, null)
    private val idleArm = VoipArmState.Snapshot(registered = false, phase = VoipArmState.Phase.IDLE, callDetectedAtMs = 0)

    @Before
    fun setUp() {
        VoipArmState.resetForTest()
        AppCallMissWatch.resetForTest()
        AppCallMissWatch.tell = { told++ }
        AppCallMissWatch.readEvidence = { voiceCall }   // an answered call, unless a test says otherwise
        AppCallMissWatch.sampleEvery = { _, task -> repeating += task; { cancelled++ } }
        AppCallMissWatch.clock = { now }
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setVoipRecordingEnabled(true)
        AppPreferences(context).setVoipAutoStartEnabled(true)
    }

    @After
    fun tearDown() {
        VoipArmState.resetForTest()
        AppCallMissWatch.resetForTest()
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    /** A hand-off at 1 000 that was not proven within its wait, then the call's IDLE at [endMs]. */
    private fun handOffNotProvenThenIdle(endMs: Long = 60_000L, arm: VoipArmState.Snapshot = idleArm) {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.sample(token)   // one wait turn's read
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_STARTED))
        AppCallMissWatch.onPhoneIdle(context, endMs, arm)
    }

    // The decision, from the stamps.

    @Test
    fun `decide - a capture opened after the wait is a late take-over, no notice`() {
        val d = AppCallMissWatch.decide(1_000, 60_000, none.copy(armedAtMs = 4_500, recordingAtMs = 5_200), settingsRecord = true)
        assertEquals(Verdict.TAKEN_LATE, d.verdict)
        assertEquals(4_200L, d.afterMs)
    }

    @Test
    fun `decide - a per-app rule that excluded the call is logged only`() {
        assertEquals(Verdict.EXCLUDED_BY_RULE, AppCallMissWatch.decide(1_000, 60_000, none.copy(armedAtMs = 4_500, excludedAtMs = 5_000), true).verdict)
    }

    @Test
    fun `decide - the app-call path reported the call itself, no second notice`() {
        assertEquals(Verdict.RECEIVER_TOLD, AppCallMissWatch.decide(1_000, 60_000, none.copy(armedAtMs = 4_500, receiverToldAtMs = 4_600), true).verdict)
    }

    @Test
    fun `decide - armed late but never recording, nothing excluded and nobody told - the notice`() {
        assertEquals(Verdict.TELL, AppCallMissWatch.decide(1_000, 60_000, none.copy(armedAtMs = 4_500), true).verdict)
        assertEquals(Verdict.TELL, AppCallMissWatch.decide(1_000, 60_000, none, true).verdict)
    }

    @Test
    fun `decide - stamps from before this hand-off never decide it`() {
        val earlier = Marks(armedAtMs = 900, excludedAtMs = 900, recordingAtMs = 900, receiverToldAtMs = 900)
        assertEquals(Verdict.TELL, AppCallMissWatch.decide(1_000, 60_000, earlier, true).verdict)
    }

    @Test
    fun `decide - settings that do not record app calls get no notice`() {
        assertEquals(Verdict.SETTINGS_DO_NOT_RECORD, AppCallMissWatch.decide(1_000, 60_000, none, settingsRecord = false).verdict)
    }

    @Test
    fun `decide - a call that ended within the hand-off's wait is too short to judge`() {
        assertEquals(Verdict.TOO_SHORT, AppCallMissWatch.decide(1_000, 1_000 + AppCallMissWatch.TOO_SHORT_MS - 1, none, true).verdict)
    }

    // The four branches at the call's end, through the marker and the real stamps.

    @Test
    fun `branch 1 - the recorder took the call after the wait - the late take-over line, no notice`() {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_STARTED))
        VoipArmState.onArmed(4_500L)
        VoipArmState.onRecording(5_000L)
        VoipArmState.onCallOver()
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
        assertEquals(0, told)
        assertTrue(log().contains("#469 app-call recorder took the call after 4000 ms"))
    }

    @Test
    fun `branch 2 - excluded by the user's rule - logged only`() {
        VoipArmState.onExcludedByAppRule(4_000L)
        handOffNotProvenThenIdle()
        assertEquals(0, told)
        assertTrue(log().contains("#469 call end: the user's own rule kept this app call from being recorded"))
    }

    @Test
    fun `branch 3 - the recorder refused with its own notice - no second notice`() {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_STARTED))
        VoipArmState.onReceiverTold(4_000L)
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
        assertEquals(0, told)
        assertTrue(log().contains("#469 call end: the app-call path reported this call itself"))
    }

    @Test
    fun `branch 4 - never taken, settings record, nobody told - the notice, once`() {
        handOffNotProvenThenIdle()
        assertEquals(1, told)
        assertTrue(log().contains("#469 call end: no app-call recorder took this call (the app-call detector did not start); the user is told"))
        AppCallMissWatch.onPhoneIdle(context, 61_000L, idleArm)
        assertEquals("a repeated IDLE decides nothing twice", 1, told)
    }

    @Test
    fun `nothing is told at the end of the wait, only at the call's end`() {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_STARTED))
        assertEquals(0, told)
    }

    @Test
    fun `a proven hand-off leaves nothing to decide`() {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.Proven(400, AppCallHandOff.Proof.ARMED))
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
        assertEquals(0, told)
    }

    @Test
    fun `the user's settings switched off get no notice`() {
        AppPreferences(context).setVoipRecordingEnabled(false)
        handOffNotProvenThenIdle()
        assertEquals(0, told)
        assertTrue(log().contains("#469 call end: the user's settings do not record this app call"))
    }

    @Test
    fun `IDLE while the detector still holds the call waits for it to let go`() {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        VoipArmState.onArmed(4_500L)
        AppCallMissWatch.onPhoneIdle(context, 60_000L, VoipArmState.snapshot())
        assertEquals("not decided while the detector holds the call", 0, told)
        assertTrue(log().contains("#469 call end: the app-call detector still holds the call; decided when it lets go"))
        VoipArmState.onRecording(60_100L)   // its start went through just before it let go
        VoipArmState.onCallOver()
        assertEquals(0, told)
        assertTrue(log().contains("#469 app-call recorder took the call after 59100 ms"))
    }

    @Test
    fun `an old hand-off's end never touches a newer marker`() {
        val first = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffStarted(context, 1_000L)   // same millisecond: the tokens still tell them apart
        AppCallMissWatch.onHandOffEnded(first, AppCallHandOff.Outcome.Proven(10, AppCallHandOff.Proof.ARMED))
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
        assertEquals("the newer, unproven hand-off is still decided", 1, told)
    }

    // Review R2-M1: an unanswered ring-out is not a missed call (issue #29's CallEvidence, sampled during the call).

    /**
     * A hand-off at 1 s whose 30 wait turns (every 100 ms) read [during], then the repeating read once a second reads [after]
     * from 4 s, except while the clock is in [frozen] (no read: a frozen process); the call ends at 60 s.
     */
    private fun ringFor(during: List<Int>?, after: List<Int>?, frozen: LongRange = LongRange.EMPTY) {
        AppCallMissWatch.readEvidence = { during }
        now = 1_000L
        val token = AppCallMissWatch.onHandOffStarted(context, now)
        repeat(30) { AppCallMissWatch.sample(token); now += 100 }
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.KEEP_ALIVE_REFUSED))
        AppCallMissWatch.readEvidence = { after }
        for (t in 4_000L..60_000L step 1_000L) {
            now = t
            if (t !in frozen) repeating.forEach(Runnable::run)
        }
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
    }

    @Test
    fun `R2-M1 - an unanswered ring-out over 3 s gets no notice, and the line says why`() {
        ringFor(during = emptyList(), after = emptyList())
        assertEquals(0, told)
        assertTrue(log().contains("#469 no notice: unanswered (no call capture seen)"))
    }

    @Test
    fun `R2-M1 - a call answered after the wait (capture seen once) gets the notice`() {
        ringFor(during = emptyList(), after = voiceCall)
        assertEquals(1, told)
        assertTrue(log().contains("the user is told (call capture seen)"))
    }

    @Test
    fun `R2-M1 - an evidence list that cannot be read gets the notice, and the line says so`() {
        ringFor(during = null, after = null)
        assertEquals(1, told)
        assertTrue(log().contains("the user is told (evidence unreadable)"))
    }

    @Test
    fun `R2-M1 - the read repeats after the wait, once a second, and stops when the call ends`() {
        var every = 0L
        AppCallMissWatch.sampleEvery = { ms, task -> every = ms; repeating += task; { cancelled++ } }
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        assertEquals(AppCallMissWatch.EVIDENCE_EVERY_MS, every)
        assertEquals(1, repeating.size)
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
        assertEquals("stopped at the call's end", 1, cancelled)
    }

    // Review R2-L1: a marker is decided only by its own call's IDLE.

    @Test
    fun `R2-L1 - a marker made when no call was known is never decided by a later call's IDLE`() {
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)   // no phone state seen in this process
        AppCallMissWatch.sample(token)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        AppCallMissWatch.onPhoneNonIdle(context)   // a different call rings ...
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)   // ... and ends
        assertEquals(0, told)
        assertTrue(log().contains("#469 a hand-off marker of an earlier call was never decided by that call's end; dropped undecided (R2-L1)"))
    }

    @Test
    fun `R2-L1 - a hand-off that began after its call's IDLE is decided at once, never by a later call`() {
        AppCallMissWatch.onPhoneNonIdle(context)
        AppCallMissWatch.onPhoneIdle(context, 5_000L, idleArm)   // the call ended before its START was handled
        val token = AppCallMissWatch.onHandOffStarted(context, 6_000L)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        assertTrue(log().contains("#469 call end: the call had already ended when the hand-off began"))
        AppCallMissWatch.onPhoneNonIdle(context)
        AppCallMissWatch.onPhoneIdle(context, 90_000L, idleArm)
        assertEquals(0, told)
    }

    @Test
    fun `R2-L1 - the hand-off's own call's IDLE still decides it`() {
        AppCallMissWatch.onPhoneNonIdle(context)
        AppCallMissWatch.onPhoneNonIdle(context)   // a repeated OFFHOOK of the same call
        val token = AppCallMissWatch.onHandOffStarted(context, 1_000L)
        AppCallMissWatch.sample(token)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        AppCallMissWatch.onPhoneIdle(context, 60_000L, idleArm)
        assertEquals(1, told)
    }

    // Review R3-M1: missing evidence is unknown, never "clean".

    @Test
    fun `R3-M1 - a 10 s hole in the reads (a frozen process) is not a clean history - the notice, with the gap`() {
        ringFor(during = emptyList(), after = emptyList(), frozen = 13_000L..22_000L)
        assertEquals(1, told)
        assertTrue(log().contains("#469 notice: evidence incomplete (gap 11000 ms)"))
    }

    @Test
    fun `R3-M1 - reads that stop and a call answered while nobody read - the notice`() {
        // Clean reads to 13 s, then the process is frozen to the IDLE: the answer at 20 s was never seen.
        ringFor(during = emptyList(), after = emptyList(), frozen = 14_000L..60_000L)
        assertEquals(1, told)
        assertTrue(log().contains("#469 notice: evidence incomplete (gap 47000 ms)"))
    }

    @Test
    fun `R3-M1 - no repeating reader registered - the notice, said so`() {
        AppCallMissWatch.sampleEvery = null
        ringFor(during = emptyList(), after = emptyList())
        assertEquals(1, told)
        assertTrue(log().contains("#469 notice: evidence incomplete (no reader)"))
    }

    // Review R3-L1: the repeating read has its own bounds.

    @Test
    fun `R3-L1 - the repeating read stops at its cap, with a line, and the hole is told`() {
        val token = AppCallMissWatch.onHandOffStarted(context, now)
        AppCallMissWatch.sample(token)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        now += AppCallMissWatch.MAX_SAMPLING_MS + 1
        repeating.forEach(Runnable::run)
        assertEquals("cancelled at the cap", 1, cancelled)
        assertTrue(log().contains("#469 the call-evidence reads stopped at their 4 h cap (R3-L1)"))
    }

    @Test
    fun `R3-L1 - the repeating read never starts once the call has ended`() {
        val token = AppCallMissWatch.onHandOffStarted(context, now)
        VoipArmState.onArmed(now)   // the detector holds the call at IDLE: the decision waits for it
        AppCallMissWatch.onPhoneIdle(context, now + 5_000L, VoipArmState.snapshot())
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven(AppCallHandOff.NotProvenWhy.DETECTOR_NOT_TAKING))
        assertEquals("no read after the call's end", 0, repeating.size)
    }
}
