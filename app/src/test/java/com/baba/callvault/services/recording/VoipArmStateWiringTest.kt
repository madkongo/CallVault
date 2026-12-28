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
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #469 / sweep H3: the proof the phone-call service reads is written by the REAL detector, on the paths a call takes:
 * registering, arming an app call already up at registration, the user's master switch, and stopping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipArmStateWiringTest {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio = context.getSystemService(AudioManager::class.java)
    private var detector: VoipCallDetector? = null

    @Before
    fun setUp() {
        VoipJudgeHistory.forgetForTest()   // the judge history is process-wide: a test starts with none
        VoipArmState.resetForTest()
        AppPreferences(context).setVoipRecordingEnabled(true)
        AppPreferences(context).setVoipAutoStartEnabled(true)
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
    }

    @After
    fun tearDown() {
        detector?.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        VoipArmState.resetForTest()
    }

    private fun startDetector(): VoipCallDetector = VoipCallDetector(context).also {
        detector = it
        it.start()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a cold process reads as no detector`() {
        val s = VoipArmState.snapshot()
        assertFalse(s.registered)
        assertEquals(VoipArmState.Phase.IDLE, s.phase)
        assertNull(VoipArmState.abortForCarrierCall)
    }

    @Test
    fun `an app call already up when the detector starts is armed - the hand-off's proof`() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        startDetector()
        val s = VoipArmState.snapshot()
        assertTrue(s.registered)
        assertEquals(VoipArmState.Phase.ARMED, s.phase)
        assertNotNull("the in-process abort is offered while registered (H3)", VoipArmState.abortForCarrierCall)
    }

    @Test
    fun `the master switch off is the user's rule, a proven decision`() {
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        startDetector()
        assertEquals(VoipArmState.Phase.EXCLUDED_BY_RULE, VoipArmState.snapshot().phase)
    }

    @Test
    fun `no app call up - registered but holding nothing`() {
        audio.mode = AudioManager.MODE_NORMAL
        startDetector()
        val s = VoipArmState.snapshot()
        assertTrue(s.registered)
        assertEquals(VoipArmState.Phase.IDLE, s.phase)
    }

    @Test
    fun `the in-process carrier abort ends the held call and clears the proof (H3)`() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        startDetector()
        VoipArmState.abortForCarrierCall!!.invoke()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(VoipArmState.Phase.IDLE, VoipArmState.snapshot().phase)
    }

    @Test
    fun `stopping the detector withdraws the proof and the abort`() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        startDetector()
        detector!!.stop()
        shadowOf(Looper.getMainLooper()).idle()
        val s = VoipArmState.snapshot()
        assertFalse(s.registered)
        assertEquals(VoipArmState.Phase.IDLE, s.phase)
        assertNull(VoipArmState.abortForCarrierCall)
    }
}
