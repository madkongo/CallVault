package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #325 (C178), against the REAL [VoipCallDetector]: the normal-mode watcher asks the recorder host for `dumpsys audio`
 * (the "voip_owners" dump) only when a judge is due, that is a candidate with BOTH a call-voice player and a call-voice recording
 * that reached its confirm. One side live, extra player flips, or a change during a recorded call cost nothing. What is detected
 * and when is unchanged: the same event sequence still starts the call and still writes the always-on lines.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipOwnersLookupCostTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val am get() = context.getSystemService(AudioManager::class.java)
    private val lineUid = 10_321
    private val lineApp = "jp.naver.line.android"
    private val ownersCalls = AtomicInteger(0)
    private var detector: VoipCallDetector? = null
    private var savedReady: ((RecorderConnection.ReadyRecord) -> Unit)? = null

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val prefs = AppPreferences(context)
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        prefs.setVoipAutoStartEnabled(true)
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.mayStartNow(any()) } returns true
        mockkObject(VoipIdentityReader)
        every { VoipIdentityReader.read(any(), any(), any(), any(), any()) } returns CallAppIdentity.UNKNOWN_VERDICT
        mockkObject(VoipRecordingCoordinator)
        every { VoipRecordingCoordinator.startFromWorker(any(), any()) } returns VoipRecordingCoordinator.StartResult.STARTED
        shadowOf(context.packageManager).setPackagesForUid(lineUid, lineApp)
        savedReady = RecorderConnection.onDaemonReady
        RecorderConnection.onDaemonReady = null
        RecorderConnection.resetReadyForTest() // a binder delivered with no hook is parked; none may be left for the next test
        ownersCalls.set(0)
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

    private val ownersDump = "  AudioPlaybackConfiguration piid:1 type:android.media.AudioTrack u/pid:$lineUid/4242 state:started " +
        "attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800\n" +
        "  riid 1; active? true\n" +
        "    rec ... source client=VOICE_COMMUNICATION -- uid:$lineUid -- pack:$lineApp -- session:1\n"

    private fun hostAnswers() {
        val service = mockk<IRecorderService>(relaxed = true)
        every { service.diagnosticDump("voip_owners", any()) } answers { ownersCalls.incrementAndGet(); ownersDump }
        every { service.asBinder() } returns mockk(relaxed = true)
        RecorderConnection.onBinderReceived(service)
    }

    private fun voicePlayers(count: Int) = shadowOf(am).setActivePlaybackConfigurationsFor(
        List(count) { AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build() },
        true,
    )

    private fun voiceRecording(on: Boolean) = shadowOf(am).setActiveRecordingConfigurations(
        if (on) listOf(shadowOf(am).createActiveRecordingConfiguration(1, MediaRecorder.AudioSource.VOICE_COMMUNICATION, lineApp)) else emptyList(),
        true,
    )

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun run(ms: Long, done: () -> Boolean = { false }) {
        var simulated = 0L
        while (!done() && simulated < ms) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            simulated += 250
            Thread.sleep(10)
        }
    }

    private fun startDetector(): VoipCallDetector {
        am.mode = AudioManager.MODE_NORMAL
        return VoipCallDetector(context).also { detector = it; it.sync() }
    }

    @Test
    fun one_side_live_never_asks_the_host_however_often_the_audio_changes() {
        hostAnswers()
        startDetector()
        for (n in listOf(1, 2, 1, 3, 1)) { voicePlayers(n); run(500) }   // a player alone, its count flipping
        voicePlayers(0)
        for (n in 1..3) { voiceRecording(true); run(300); voiceRecording(false); run(300) }   // a recording alone
        assertEquals(log(), 0, ownersCalls.get())
        assertTrue(log(), !log().contains("normal-mode voice audio"))
    }

    @Test
    fun a_pair_that_reaches_its_confirm_is_looked_up_once_and_starts_the_call_as_before() {
        hostAnswers()
        startDetector()
        voicePlayers(1)
        run(500)
        voiceRecording(true)
        run(30_000) { log().contains("normal-mode app call detected") }
        assertEquals(log(), 1, ownersCalls.get())
        assertTrue(log(), log().contains("normal-mode app call detected"))
        assertEquals(log(), 1, log().lines().count { it.contains("normal-mode voice audio:") })
    }

    @Test
    fun a_pair_gone_before_its_confirm_is_never_looked_up() {
        hostAnswers()
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(VoipNormalModePolicy.HOLD_MS / 2)
        voiceRecording(false)
        run(5_000)
        assertEquals(log(), 0, ownersCalls.get())
        assertTrue(log(), !log().contains("normal-mode app call detected"))
    }

    @Test
    fun audio_changes_during_a_recorded_call_cost_no_lookup() {
        hostAnswers()
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(30_000) { log().contains("normal-mode app call detected") }
        assertTrue("the call must have started first:\n${log()}", log().contains("normal-mode app call detected"))
        val before = ownersCalls.get()
        for (n in listOf(2, 1, 3, 1)) { voicePlayers(n); run(500) }
        assertEquals(log(), before, ownersCalls.get())
    }

    @Test
    fun host_not_connected_is_said_once_per_episode_while_the_judge_keeps_retrying() {
        startDetector()   // no recorder host connected
        voicePlayers(1); voiceRecording(true)
        run(VoipNormalModePolicy.HOLD_MS + 4 * VoipNormalModePolicy.JUDGE_RETRY_MS + 1_000)
        val retries = log().lines().count { it.contains("gave no answer") }
        assertTrue("the judge must keep retrying: $retries\n${log()}", retries >= 2)
        assertEquals(log(), 1, log().lines().count { it.contains("recorder host not connected") })
    }
}
