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
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallDecisionJournal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-A1 (design §2.3, §9 VoipDecisionWiringTest): the app-call refusals that used to leave nothing (the master switch off and
 * app-call recording off at the detector, app-call recording off at the coordinator) and the detector's OFFER each write one
 * always-on line to the decisions file, through the real [VoipCallDetector] and [VoipRecordingCoordinator].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipDecisionWiringTest {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val prefs = AppPreferences(context)
    private var detector: VoipCallDetector? = null

    @Before
    fun setUp() {
        VoipJudgeHistory.forgetForTest()   // the judge history is process-wide: a test starts with none
        VoipArmState.resetForTest()
        AlwaysOnWriter.resetForTest()
        File(context.filesDir, "call_decisions.txt").delete()
        prefs.setVoipRecordingEnabled(true)
        prefs.setVoipAutoStartEnabled(true)
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setLoggingEnabled(false)
    }

    @After
    fun tearDown() {
        detector?.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        VoipArmState.resetForTest()
        AlwaysOnWriter.resetForTest()
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun appCallAtDetectorStart() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        detector = VoipCallDetector(context).also {
            it.start()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun decisions(): List<String> = CallDecisionJournal.readForReport(context).orEmpty().lines().filter { it.isNotBlank() }

    @Test
    fun `the master switch off at the detector`() {
        prefs.setRecordingState(RecordingState.STOPPED)
        appCallAtDetectorStart()
        val lines = decisions()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("app call outcome: NOT STARTED (master_switch_off: the master recording switch is off)"))
    }

    @Test
    fun `app-call recording off at the detector`() {
        // The detector only starts with app-call recording on; switched off while it runs, before its owner's sync(), an app
        // call's mode change reaches the IGNORE branch. The mode listener is driven by its own evaluate (Robolectric sends none).
        audio.mode = AudioManager.MODE_NORMAL
        detector = VoipCallDetector(context).also {
            it.start()
            shadowOf(Looper.getMainLooper()).idle()
        }
        prefs.setVoipRecordingEnabled(false)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        VoipCallDetector::class.java.getDeclaredMethod("evaluate", Int::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(detector, AudioManager.MODE_IN_COMMUNICATION)
        shadowOf(Looper.getMainLooper()).idle()
        val lines = decisions()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("app call outcome: NOT STARTED (voip_switched_off: app-call recording is switched off)"))
    }

    @Test
    fun `auto-start off at the detector is an OFFER line`() {
        prefs.setVoipAutoStartEnabled(false)
        appCallAtDetectorStart()
        assertTrue(decisions().toString(), decisions().any { it.endsWith("app call decision: OFFER (auto-start off; recorded only if Record is tapped)") })
    }

    @Test
    fun `app-call recording off at the coordinator`() {
        prefs.setVoipRecordingEnabled(false)
        assertEquals(VoipRecordingCoordinator.StartResult.NOT_STARTED, VoipRecordingCoordinator.onCallStarted(context))
        val lines = decisions()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("app call outcome: NOT STARTED (voip_switched_off: "))
    }
}
