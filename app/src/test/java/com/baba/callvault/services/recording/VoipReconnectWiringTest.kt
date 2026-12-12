/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.app.NotificationManager
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.StartRefusals
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.WaitingRecordings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G03-A round 2 (A1-1, HIGH; design §2.5 + §5.1): a recorder that comes back during a call whose call-voice track predates
 * its arm must NOT record the near side only. End to end through the real pieces: [VoipStartRecovery] hands the episode
 * over, [VoipStartRun] + [VoipStartEffects] decide, the real coordinator starts, and a fake recorder refuses with
 * LateStartCheck's TOO_LATE line. Nothing is kept, the outcome is honest, and a re-entry posts no notice of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipReconnectWiringTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** A recorder whose capture start answers [accept]; [tooLate]: it refuses the attempt with LateStartCheck's reason. */
    private class FakeRecorder(val accept: Boolean, val tooLate: Boolean) : IRecorderService.Default() {
        private var attempt = 0L
        override fun diagnosticDump(key: String?, arg: String?): String? = when (key) {
            StartRefusals.ATTEMPT_KEY -> attempt.toString()
            StartRefusals.REFUSAL_KEY -> if (tooLate && starts > 0) "$attempt:${StartRefusals.TOO_LATE}" else ""
            else -> null
        }
        var starts = 0
        override fun startVoipRecording(codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?): Boolean {
            starts++
            attempt++
            runCatching { outFd?.close() }
            return accept
        }
        override fun captureDiagnostics(): String = ""
        override fun isRecording(): Boolean = false
        override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String =
            "v1;cap=10412:VC:false;play=10412;mode=10395;tel=not-read;filtered=0;ms=2"
    }

    @Before fun setUp() {
        BoundedCall.forgetForTest()
        val prefs = AppPreferences(app)
        prefs.setVoipRecordingEnabled(true)
        app.getSystemService(NotificationManager::class.java).cancelAll()
    }

    @After fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        VoipStartRecovery.onRecorderReady = null
    }

    private fun audioFilesLeft(): List<String> = listOfNotNull(WaitingRecordings.dirOrNull(app), SafHelper.stagingDirOrNull(app))
        .flatMap { it.listFiles().orEmpty().toList() }.filter { it.isFile && it.length() >= 0 && !it.name.endsWith(".json") }.map { it.name }

    private fun request(trigger: String) = StartRequest(
        episode = 9, verdict = CallAppIdentity.UNKNOWN_VERDICT, endsAtPost = VoipRecordingCoordinator.callEndCount, manual = false,
        viaNormalMode = false, callDetectedAt = 0L, trigger = trigger, readMs = 0L, confirmMs = 0L, isLive = { true },
    )

    private fun notices() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.size

    @Test fun `mid-call reconnect, end to end - the TOO_LATE refusal keeps no file, says so, and posts no second notice`() {
        val rec = FakeRecorder(accept = false, tooLate = true)
        val results = mutableListOf<VoipRecordingCoordinator.StartResult>()
        // The chain onDaemonReady -> recorderConnected -> the detector's restart, with the detector replaced by the same run it builds.
        VoipStartRecovery.onRecorderReady = { w ->
            RecorderConnection.onBinderReceived(rec)
            val host = object : VoipStartEffects.Host {
                override fun isLive(episode: Int) = episode == w.episode
                override fun onMain(work: Runnable) = work.run()
                override fun afterAct() = Unit
                override fun read(gate: DeepReadGate?) = VoipIdentityReader.read(app, rec)
                override fun start(request: StartRequest): VoipRecordingCoordinator.StartResult =
                    VoipRecordingCoordinator.startFromWorker(app, request).also { results += it }
                override fun onTooLate(episode: Int) = Unit
                override fun callerFor(pkg: String): String? = null
            }
            val fx = VoipStartEffects(app, VoipStartEffects.CallInfo(false, false, 0L, VoipRecordingCoordinator.callEndCount, VoipStartEffects.TRIGGER_RECONNECT),
                CallIdentityCache({ 0L }), host)
            val q = ArrayDeque<Runnable>()
            val run = VoipStartRun(w.episode, object : VoipStartRun.Scheduler {
                override fun post(work: Runnable): Boolean { q.addLast(work); return true }
                override fun postDelayed(work: Runnable, delayMs: Long) = true
                override fun remove(work: Runnable) { q.remove(work) }
            }, fx) { 0L }
            run.begin()
            VoipIdentityReader.isMainThreadForTest = { false }
            while (q.isNotEmpty()) q.removeFirst().run()
            VoipIdentityReader.isMainThreadForTest = null
        }
        VoipStartRecovery.waitFor(episode = 9)
        VoipStartRecovery.recorderConnected()

        assertEquals(listOf(VoipRecordingCoordinator.StartResult.TOO_LATE), results)
        assertEquals(1, rec.starts)
        assertFalse(VoipRecordingCoordinator.isRecording)
        assertEquals("no near-only file is kept", emptyList<String>(), audioFilesLeft())
        val log = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(log, log.contains("started_too_late"))
        assertTrue("a re-entry posts no notice of its own (one message per call, §2.5)", log.contains("(no notice of its own)"))
        assertEquals(0, notices())
    }

    @Test fun `an ordinary start refused as TOO_LATE asks for its one notice`() {
        RecorderConnection.onBinderReceived(FakeRecorder(accept = false, tooLate = true))
        val result = VoipRecordingCoordinator.startFromWorker(app, request(VoipStartEffects.TRIGGER_START))
        assertEquals(VoipRecordingCoordinator.StartResult.TOO_LATE, result)
        assertEquals(emptyList<String>(), audioFilesLeft())
        // The notice itself is gated by CallEvidence (nothing looks like a call under Robolectric); the start asks for it.
        val log = UsbDebuggingEvents.readForReport(app).orEmpty()
        val line = log.lines().last { it.contains("refused, the call's audio began before the capture policy was armed") }
        assertFalse(line, line.contains("no notice of its own"))
    }

    @Test fun `an old recorder's plain refusal stays generic and still keeps nothing`() {
        RecorderConnection.onBinderReceived(FakeRecorder(accept = false, tooLate = false))
        val result = VoipRecordingCoordinator.startFromWorker(app, request(VoipStartEffects.TRIGGER_RECONNECT))
        assertEquals(VoipRecordingCoordinator.StartResult.REFUSED, result)
        assertEquals(emptyList<String>(), audioFilesLeft())
        assertEquals("re-entry: the not-ready record reports it at the call's end", 0, notices())
    }
}
