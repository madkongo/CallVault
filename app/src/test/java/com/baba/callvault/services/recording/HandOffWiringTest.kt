/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.call.CallSessionManager
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BabApps #469 through the real [RecordingForegroundService] (review M2): a START that looks like an app call with no app-call
 * recorder running requests the keep-alive, opens no phone-call capture, stops the service, and the user is told only at the
 * call's end (review M1, through the real [CallSessionManager] IDLE). Also the hand-off's clean-up scoping (reviews L1).
 *
 * The hand-off's wait turns run on a fake clock ([RecordingForegroundService.handOffSleep]); no wall-clock assertion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandOffWiringTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val realSleep = RecordingForegroundService.handOffSleep
    private val audio = app.getSystemService(AudioManager::class.java)

    /** Each wait turn advances the fake clock; [onTurn] runs first, on the hand-off's IO thread. */
    @Volatile private var onTurn: () -> Unit = {}

    @Before
    fun setUp() {
        // The service and the call-end IDLE queue work: into our own WorkManager
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        VoipArmState.resetForTest()
        AppCallMissWatch.resetForTest()
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(true)
        AppPreferences(app).setVoipAutoStartEnabled(true)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION   // the audio mode says app call
        AppCallMissWatch.sampleEvery = { _, _ -> {} }   // no background reads in these tests
        RecordingForegroundService.handOffSleep = { ms ->
            onTurn()
            ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
        }
    }

    @After
    fun tearDown() {
        RecordingForegroundService.handOffSleep = realSleep
        audio.mode = AudioManager.MODE_NORMAL
        VoipArmState.resetForTest()
        AppCallMissWatch.resetForTest()
    }

    private fun log(): String = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun service(): ServiceController<RecordingForegroundService> =
        Robolectric.buildService(RecordingForegroundService::class.java).create()

    private fun start(service: RecordingForegroundService) =
        service.onStartCommand(Intent(RecordingForegroundService.ACTION_START_RECORDING), 0, 1)

    /** Runs the main looper until [done], bounded (the hand-off hops IO -> main for its stop). */
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("timed out waiting for: $what\n${log()}", done())
    }

    private fun keepAliveStarts(): Int =
        shadowOf(app as Application).allStartedServices.count { it.component?.className == DaemonKeepAliveService::class.java.name }

    private fun state(service: RecordingForegroundService): RecordingServiceState =
        RecordingForegroundService::class.java.getDeclaredField("currentState").apply { isAccessible = true }.get(service) as RecordingServiceState

    private fun missedNotices(): List<Notification> {
        val text = app.getString(R.string.voip_missed_handoff_not_taken)
        return shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
            // G12-C: the notice's text is the cause's own words, then the call's time on its own line.
            .filter { it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.startsWith(text) == true }
    }

    /** The call's IDLE through the real call-session manager; its delayed after-call check is cancelled (test isolation). */
    private fun callEnds() {
        val manager = CallSessionManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(app)
        try {
            manager.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            (CallSessionManager::class.java.getDeclaredField("managerScope").apply { isAccessible = true }.get(manager) as kotlinx.coroutines.CoroutineScope)
                .coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun `cold app-call START - keep-alive requested, no capture, service stopped, the notice only at the call's end`() {
        AppCallMissWatch.readEvidence = { listOf(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION) }   // the call was answered
        val controller = service()
        val rfs = controller.get()
        start(rfs)
        until("the hand-off's outcome and the service stop") {
            log().contains("#469 hand-off not proven") && shadowOf(rfs).isStoppedBySelf
        }
        assertEquals("the keep-alive was started, once", 1, keepAliveStarts())
        assertTrue(log().contains("#469 start: looks like an app call; hand off"))
        assertTrue(log().contains("#469 hand-off not proven: the app-call detector did not start"))
        val st = state(rfs)
        assertFalse("no phone-call capture of an app call: $st", st is RecordingServiceState.Active || st is RecordingServiceState.Starting)
        assertEquals("nothing is told at the end of the 3 s wait", 0, missedNotices().size)

        callEnds()
        assertEquals("told once, at the call's end", 1, missedNotices().size)
        assertTrue(log().contains("#469 call end: no app-call recorder took this call (the app-call detector did not start); the user is told"))
    }

    @Test
    fun `R2-M1 - a cold unanswered ring-out, read through the real evidence on each wait turn, gets no notice`() {
        val rfs = service().get()
        start(rfs)
        until("the unproven hand-off") { log().contains("#469 hand-off not proven") && shadowOf(rfs).isStoppedBySelf }
        callEnds()
        assertEquals(0, missedNotices().size)
        assertTrue(log().contains("#469 no notice: unanswered (no call capture seen)"))
    }

    @Test
    fun `the detector arms during the wait - stands down with the proven line, no notice at the end`() {
        var turns = 0
        onTurn = { if (++turns == 4) VoipArmState.onArmed(android.os.SystemClock.elapsedRealtime()) }
        val rfs = service().get()
        start(rfs)
        until("the proven hand-off") { log().contains("#469 handed to VoIP recorder (armed after") && shadowOf(rfs).isStoppedBySelf }
        callEnds()
        assertEquals(0, missedNotices().size)
    }

    @Test
    fun `the detector arms and records after the wait - the late take-over line, no notice`() {
        val rfs = service().get()
        start(rfs)
        until("the unproven hand-off") { log().contains("#469 hand-off not proven") && shadowOf(rfs).isStoppedBySelf }
        val now = android.os.SystemClock.elapsedRealtime()
        VoipArmState.onArmed(now + 1_000)
        VoipArmState.onRecording(now + 1_500)
        VoipArmState.onCallOver()
        callEnds()
        assertEquals(0, missedNotices().size)
        assertTrue(log().contains("#469 app-call recorder took the call after"))
    }

    @Test
    fun `the real service's START reads app-call settings - VoIP off is a phone call, never a hand-off`() {
        val rfs = service().get()
        val verdict = RecordingForegroundService::class.java.getDeclaredMethod("appCallAtStart").apply { isAccessible = true }
        fun read(): Any? = verdict.invoke(rfs).let { (it as? Pair<*, *>)?.first ?: it }
        assertEquals(RecordingPolicy.AppCallAtStart.HAND_OFF, read())
        AppPreferences(app).setVoipRecordingEnabled(false)
        assertEquals(RecordingPolicy.AppCallAtStart.CARRIER, read())
    }

    @Test
    fun `L1 - a second START of the same call is ignored with an always-on line, a START after a STOP is the next call`() {
        val release = CountDownLatch(1)
        onTurn = { release.await(10, TimeUnit.SECONDS) }
        val rfs = service().get()
        start(rfs)
        until("the first hand-off is running") { keepAliveStarts() == 1 }

        start(rfs)   // same call: a repeated OFFHOOK
        until("the drop line") { log().contains("#469 a second START during this call's hand-off is ignored (same call)") }

        rfs.onStartCommand(Intent(RecordingForegroundService.ACTION_STOP_RECORDING), 0, 2)
        start(rfs)   // the next call, while the first hand-off has not finished its wait
        until("the next call's own hand-off started the keep-alive again") { keepAliveStarts() == 2 }

        release.countDown()
        until("both hand-offs ended") {
            log().contains("#469 hand-off: the call ended after") && log().contains("#469 hand-off not proven")
        }
        until("the first hand-off's clean-up never stops the newer one's service (R3-M1)") {
            log().contains("its #469 hand-off service stop is skipped (R3-M1)")
        }
    }
}
