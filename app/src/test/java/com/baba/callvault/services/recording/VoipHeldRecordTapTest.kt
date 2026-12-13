/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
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
import java.time.Duration

/**
 * G07-B r2 H1, against the REAL [VoipCallDetector]: a Record tap that reaches a detector still in its first check of a normal-mode
 * call (LINE: MODE_NORMAL, a call-voice player and a call-voice recording, confirmed after [VoipNormalModePolicy.HOLD_MS] and the
 * owners judge) is held until that check ends, then acted on. Round 1 cancelled the prompt and dropped the tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipHeldRecordTapTest {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = context.getSystemService(NotificationManager::class.java)
    private val am get() = context.getSystemService(AudioManager::class.java)
    private val lineUid = 10_321

    /** The start worker's line for a Record tap's start (VoipStartHost.recordTap). */
    private val TAP_RECORDS = "-> RECORD (a tap outranks the app list)"

    /** How many owner lookups the recorder host leaves unanswered before it answers (r2b N2). */
    private var silentJudges = 0
    private var detector: VoipCallDetector? = null
    private var savedReady: ((RecorderConnection.ReadyRecord) -> Unit)? = null

    @Before
    fun setUp() {
        VoipJudgeHistory.forgetForTest()   // the judge history is process-wide: a test starts with none
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val prefs = AppPreferences(context)
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        prefs.setVoipAutoStartEnabled(false) // Ask me
        nm.cancelAll()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.mayStartNow(any()) } returns true
        mockkObject(VoipIdentityReader)
        every { VoipIdentityReader.read(any(), any(), any(), any(), any()) } returns CallAppIdentity.UNKNOWN_VERDICT
        mockkObject(VoipRecordingCoordinator)
        every { VoipRecordingCoordinator.startFromWorker(any(), any()) } returns VoipRecordingCoordinator.StartResult.STARTED
        shadowOf(context.packageManager).setPackagesForUid(lineUid, "jp.naver.line.android")
        savedReady = RecorderConnection.onDaemonReady
        RecorderConnection.onDaemonReady = null
        RecorderConnection.resetReadyForTest() // a binder delivered with no hook is parked; none may be left for the next test
    }

    @After
    fun tearDown() {
        detector?.destroy()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderConnection.resetReadyForTest()
        RecorderConnection.onDaemonReady = savedReady
        shadowOf(am).setActivePlaybackConfigurationsFor(emptyList())
        shadowOf(am).setActiveRecordingConfigurations(emptyList(), false)
        unmockkAll()
    }

    /** A LINE call that never leaves MODE_NORMAL, and the recorder host answering who owns its audio as [owner]. */
    private fun lineCallUp(owner: String = "jp.naver.line.android") {
        if (owner != "jp.naver.line.android") shadowOf(context.packageManager).setPackagesForUid(lineUid, owner)
        am.mode = AudioManager.MODE_NORMAL
        shadowOf(am).setActivePlaybackConfigurationsFor(
            listOf(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()),
        )
        shadowOf(am).setActiveRecordingConfigurations(
            listOf(shadowOf(am).createActiveRecordingConfiguration(1, MediaRecorder.AudioSource.VOICE_COMMUNICATION, owner)), false,
        )
        val dump = "  AudioPlaybackConfiguration piid:1 type:android.media.AudioTrack u/pid:$lineUid/4242 state:started " +
            "attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800\n" +
            "  riid 1; active? true\n" +
            "    rec ... source client=VOICE_COMMUNICATION -- uid:$lineUid -- pack:$owner -- session:1\n"
        val service = mockk<IRecorderService>(relaxed = true)
        var calls = 0
        every { service.diagnosticDump("voip_owners", any()) } answers { if (++calls <= silentJudges) null else dump }
        every { service.asBinder() } returns mockk(relaxed = true)
        RecorderConnection.onBinderReceived(service)
    }

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    /** Runs the main looper through the hold and the judge (whose owners lookup answers on its own thread). */
    private fun runUntil(maxSimulatedMs: Long, done: () -> Boolean) {
        var simulated = 0L
        while (!done() && simulated < maxSimulatedMs) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            simulated += 250
            Thread.sleep(10) // the owners lookup and the start worker run on their own threads
        }
    }

    @Test
    fun `a Record tap during the first check of a LINE call on a cold keep-alive records`() {
        lineCallUp()
        VoipRecordPrompt.show(context, null)
        val d = VoipCallDetector(context).also { detector = it }
        d.sync() // the cold keep-alive's start: registered, the LINE pair is a candidate, not judged yet

        d.startNow() // the tap, inside the hold

        assertNotNull("the tap must not withdraw the prompt while the call is still being checked",
            shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        runUntil(30_000) { log().contains(TAP_RECORDS) }
        assertTrue("the held tap must record once the check finds the call:\n${log()}", log().contains(TAP_RECORDS))
    }

    @Test
    fun `a held tap whose check finds no app call withdraws the prompt and says so always-on`() {
        lineCallUp(owner = "com.example.game") // a call-voice pair of an app not on the list: the judge's answer is final
        VoipRecordPrompt.show(context, null)
        val d = VoipCallDetector(context).also { detector = it }
        d.sync()

        d.startNow()
        runUntil(30_000) { log().contains("record tap: no app call found after first check") }

        assertTrue(log(), log().contains("record tap: no app call found after first check"))
        assertNull(shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
        assertFalse(log(), log().contains(TAP_RECORDS))
    }

    // ---- round 2b ----

    @Test
    fun `N1, detection stopping while a tap is held says so always-on and keeps the prompt`() {
        lineCallUp()
        VoipRecordPrompt.show(context, null)
        val d = VoipCallDetector(context).also { detector = it }
        d.sync()
        d.startNow()

        d.stop()

        assertTrue(log(), log().contains("record tap: detection stopped while the tap was held; not started, the prompt stays"))
        assertNotNull(shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
    }

    @Test
    fun `N2, a start after the deadline still uses the tap the user gave, with no new prompt`() {
        silentJudges = 2 // round 4, R1 row 6: the read and its one retry stay silent; the host answers only at the first slow check
        lineCallUp()
        VoipRecordPrompt.show(context, null)
        val d = VoipCallDetector(context).also { detector = it }
        d.sync()
        d.startNow()

        runUntil(120_000) { log().contains(TAP_RECORDS) }

        assertTrue(log(), log().contains("record tap: the app-call check had no answer by its deadline; the tap stays held while this call's audio lasts"))
        assertTrue("the slow check's start must use the held tap:\n${log()}", log().contains(TAP_RECORDS))
        assertTrue(log(), log().contains("a Record tap held during its check answers the prompt; no second prompt"))
    }

    @Test
    fun `N4, a cold tap on a call already in call mode is the prompt's answer, with no second prompt`() {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        VoipRecordPrompt.show(context, null)
        val d = VoipCallDetector(context).also { detector = it }

        d.onRecordTap() // what the keep-alive does with the tap that started it

        runUntil(10_000) { log().contains(TAP_RECORDS) }
        assertTrue(log(), log().contains(TAP_RECORDS))
        assertTrue(log(), log().contains("a Record tap held during its check answers the prompt; no second prompt"))
        assertNull("no second prompt over the recording", shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
    }

    // ---- round 2c: a held tap belongs to its own call ----

    /** Holds a tap on a LINE candidate whose check never answers, past the deadline. */
    private fun tapHeldPastDeadline(): VoipCallDetector {
        silentJudges = Int.MAX_VALUE
        lineCallUp()
        VoipRecordPrompt.show(context, null)
        val d = VoipCallDetector(context).also { detector = it }
        d.sync()
        d.startNow()
        runUntil(VoipNormalModePolicy.HOLD_MS + VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES * VoipNormalModePolicy.JUDGE_RETRY_MS + 2_000) { log().contains("the tap stays held") }
        assertTrue(log(), log().contains("the tap stays held"))
        return d
    }

    private fun voicePlayers(on: Boolean) = shadowOf(am).setActivePlaybackConfigurationsFor(
        if (on) listOf(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        else emptyList(),
        true,
    )

    private fun voiceRecording(on: Boolean) = shadowOf(am).setActiveRecordingConfigurations(
        if (on) listOf(shadowOf(am).createActiveRecordingConfiguration(2, MediaRecorder.AudioSource.VOICE_COMMUNICATION, "com.example.other")) else emptyList(),
        true,
    )

    /** A new app call in call mode: the "Ask me" prompt must come back and nothing may record without it. */
    private fun newCallMustPrompt() {
        nm.cancel(VoipRecordPrompt.NOTIFICATION_ID)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        voicePlayers(true)
        runUntil(5_000) { shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID) != null || log().contains(TAP_RECORDS) }
        assertFalse("a new call must never record on an old tap:\n${log()}", log().contains(TAP_RECORDS))
    }

    @Test
    fun `r2c, a carrier call after an expired tap, then a new app call, prompts and does not record`() {
        tapHeldPastDeadline()
        am.mode = AudioManager.MODE_IN_CALL // a phone call: the pair goes
        voicePlayers(false)
        voiceRecording(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(log(), log().contains("record tap dropped: turned out to be a phone call"))
        assertFalse("a call was found: never \"no app call found\"", log().contains("no app call found"))
        am.mode = AudioManager.MODE_NORMAL

        newCallMustPrompt()

        assertNotNull("the new call must be asked about", shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
    }

    @Test
    fun `r2c, the call moving into call mode for an ignored caller after an expired tap does not record`() {
        mockkObject(VoipIgnoredCallers)
        every { VoipIgnoredCallers.checkOffMain(any(), any()) } returns VoipIgnoredCallers.OffMainCheck(true, emptyList())
        tapHeldPastDeadline()

        am.mode = AudioManager.MODE_IN_COMMUNICATION // another start, not the tap's candidate
        voicePlayers(true)
        runUntil(5_000) { log().contains(TAP_RECORDS) || log().contains("record tap dropped") }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(log(), log().contains("record tap dropped: new call"))
        assertFalse(log(), log().contains("no app call found"))

        assertFalse("an ignored caller must never be recorded on an old tap:\n${log()}", log().contains(TAP_RECORDS))
        assertNull("an ignored caller gets no prompt", shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
    }

    @Test
    fun `r2c, a call whose recording ends while a player lingers, then a new call, prompts and does not record`() {
        tapHeldPastDeadline()
        voiceRecording(false) // the pair breaks: the candidate is gone though a call-voice player lingers in NORMAL
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(log(), log().contains("record tap dropped: call ended"))

        newCallMustPrompt()

        assertNotNull(shadowOf(nm).getNotification(VoipRecordPrompt.NOTIFICATION_ID))
    }
}
