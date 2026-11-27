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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #469, round 4b: the pending hand-off marker is on disk, so a process restarted during the call still decides it (as
 * unknown: the notice), a decided call leaves no record, and a stale record is cleared without a notice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandOffRecordTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var told = 0
    private var elapsed = 50_000L
    private var wall = 1_800_000_000_000L
    private var callUp = false

    @Before
    fun setUp() {
        VoipArmState.resetForTest()
        AppCallMissWatch.resetForTest()
        HandOffRecordStore(context).clear()
        installFakes()
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setVoipRecordingEnabled(true)
        AppPreferences(context).setVoipAutoStartEnabled(true)
    }

    /** Fakes survive a simulated restart (the clocks keep running; the notice is counted). */
    private fun installFakes() {
        AppCallMissWatch.tell = { told++ }
        AppCallMissWatch.clock = { elapsed }
        AppCallMissWatch.wallClock = { wall }
        AppCallMissWatch.callUp = { callUp }
        AppCallMissWatch.sampleEvery = { _, _ -> {} }
        AppCallMissWatch.readEvidence = { listOf(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION) }
    }

    @After
    fun tearDown() {
        HandOffRecordStore(context).clear()
        VoipArmState.resetForTest()
        AppCallMissWatch.resetForTest()
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    /** A hand-off the way the service runs it: the marker, the record on disk, a read, then not proven. */
    private fun unprovenHandOff(): Long {
        AppCallMissWatch.onPhoneNonIdle(context)
        val token = AppCallMissWatch.onHandOffStarted(context, elapsed)
        AppCallMissWatch.persistStarted(context, token, elapsed)
        AppCallMissWatch.sample(token)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.NotProven("the keep-alive start was refused"))
        return token
    }

    private fun advance(ms: Long) {
        elapsed += ms
        wall += ms
    }

    @Test
    fun `a process restarted mid-call - the next start tells, with the line, and clears the record`() {
        unprovenHandOff()
        assertNotNull("on disk before the call is decided", HandOffRecordStore(context).read())
        advance(40_000)
        AppCallMissWatch.simulateRestartForTest()   // the in-memory marker is gone; the record stays
        installFakes()
        AppCallMissWatch.checkLeftover(context, atStart = true)
        assertEquals(1, told)
        assertTrue(log().contains("#469 notice: process restarted during the call"))
        assertNull(HandOffRecordStore(context).read())
    }

    @Test
    fun `a restart while the call is still up - decided at that call's IDLE, not at the start`() {
        unprovenHandOff()
        advance(10_000)
        AppCallMissWatch.simulateRestartForTest()
        installFakes()
        callUp = true
        AppCallMissWatch.checkLeftover(context, atStart = true)
        assertEquals("not while the call is up", 0, told)
        assertNotNull(HandOffRecordStore(context).read())
        callUp = false
        advance(30_000)
        AppCallMissWatch.checkLeftover(context, atStart = false)   // the call's IDLE
        assertEquals(1, told)
        assertNull(HandOffRecordStore(context).read())
    }

    @Test
    fun `a call decided in its own process leaves no record`() {
        unprovenHandOff()
        advance(30_000)
        AppCallMissWatch.onPhoneIdle(context, elapsed, VoipArmState.snapshot())
        assertEquals(1, told)
        assertNull("cleared once decided", HandOffRecordStore(context).read())
    }

    @Test
    fun `a proven hand-off leaves no record`() {
        AppCallMissWatch.onPhoneNonIdle(context)
        val token = AppCallMissWatch.onHandOffStarted(context, elapsed)
        AppCallMissWatch.persistStarted(context, token, elapsed)
        AppCallMissWatch.onHandOffEnded(token, AppCallHandOff.Outcome.Proven(300, "armed"))
        assertNull(HandOffRecordStore(context).read())
    }

    @Test
    fun `a record older than 24 h is cleared with a line and no notice`() {
        unprovenHandOff()
        advance(AppCallMissWatch.STALE_RECORD_MS + 1)
        AppCallMissWatch.simulateRestartForTest()
        installFakes()
        AppCallMissWatch.checkLeftover(context, atStart = true)
        assertEquals(0, told)
        assertTrue(log().contains("#469 a hand-off record older than 24 h"))
        assertNull(HandOffRecordStore(context).read())
    }

    @Test
    fun `a restart where the new process's recorder took the call - logged, no notice`() {
        unprovenHandOff()
        advance(5_000)
        AppCallMissWatch.simulateRestartForTest()
        installFakes()
        VoipArmState.onRecording(elapsed)   // same boot: the restarted process recorded the call
        advance(20_000)
        AppCallMissWatch.checkLeftover(context, atStart = false)
        assertEquals(0, told)
        assertTrue(log().contains("#469 app-call recorder took the call after 5000 ms; no notice (process restarted during the call)"))
    }
}
