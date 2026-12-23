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
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** BabApps #701 point 10: an app call the detector holds to be a phone call says its verdict once per episode, through the real [VoipCallDetector]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StrayStartLineTest {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio = context.getSystemService(AudioManager::class.java)
    private var detector: VoipCallDetector? = null

    @Before
    fun setUp() {
        VoipJudgeHistory.forgetForTest()
        VoipArmState.resetForTest()
        AlwaysOnWriter.resetForTest()
        File(context.filesDir, "call_decisions.txt").delete()
        AppPreferences(context).apply { setVoipRecordingEnabled(true); setVoipAutoStartEnabled(true); setRecordingState(RecordingState.ACTIVE); setLoggingEnabled(false) }
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.mayStartNow(any()) } returns false
    }

    @After
    fun tearDown() {
        detector?.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        unmockkAll()
        VoipArmState.resetForTest()
        AlwaysOnWriter.resetForTest()
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun told() = CallDecisionJournal.readForReport(context).orEmpty().lines().filter { "not recorded as an app call:" in it }

    @Test
    fun `a phone call under the app calls' mode is told once, however often it is judged`() {
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        detector = VoipCallDetector(context).also { it.start(); shadowOf(Looper.getMainLooper()).idle() }
        val evaluate = VoipCallDetector::class.java.getDeclaredMethod("evaluate", Int::class.javaPrimitiveType).apply { isAccessible = true }
        repeat(3) { evaluate.invoke(detector, AudioManager.MODE_IN_COMMUNICATION); shadowOf(Looper.getMainLooper()).idle() }
        val said = told()
        assertEquals("$said", 1, said.size)
        assertTrue(said.single(), said.single().endsWith("held to be a phone call: ${VoipStrayStartPolicy.verdict(latched = true, managedCall = true)} managed=true normalmode=false"))
    }

    @Test
    fun `normal-mode audio that comes and goes is told at most once a minute`() {
        val note = StrayStartNote()
        val verdict = VoipStrayStartPolicy.verdict(latched = true, managedCall = true)
        fun at(ms: Long) = note.refused(inEpisode = false, verdict, managed = true, viaNormalMode = true, nowMs = ms)
        assertNotNull(at(1_000))
        assertNull(at(1_000 + StrayStartNote.NORMAL_GAP_MS - 1))
        assertNotNull(at(1_000 + StrayStartNote.NORMAL_GAP_MS))
        assertNull(note.refused(inEpisode = true, verdict, managed = true, viaNormalMode = false, nowMs = 900_000))
    }
}
