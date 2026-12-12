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
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What each of the notification's buttons does, read from the real builders. */
internal object LockScreenNoticeProbe {
    val app: Application get() = ApplicationProvider.getApplicationContext()

    fun carrier(): Notification {
        val engine = mockk<AudioRecordingEngine>(relaxed = true)
        every { engine.supportsPause } returns true
        val meta = com.baba.callvault.data.recordings.RecordingMetadata(
            rawPhoneNumber = "+972521234567",
            direction = com.baba.callvault.data.recordings.RecordingDirection.INCOMING,
        )
        return RecordingNotificationHelper(app).getNotification(RecordingServiceState.Active(engine, isPaused = false, metadata = meta))
    }

    fun carrierPaused(): Notification {
        val engine = mockk<AudioRecordingEngine>(relaxed = true)
        every { engine.supportsPause } returns true
        val meta = com.baba.callvault.data.recordings.RecordingMetadata(
            rawPhoneNumber = "+972521234567",
            direction = com.baba.callvault.data.recordings.RecordingDirection.INCOMING,
        )
        return RecordingNotificationHelper(app).getNotification(RecordingServiceState.Active(engine, isPaused = true, metadata = meta))
    }

    fun voip(paused: Boolean = false): Notification = VoipRecordingNotification.build(app, "WhatsApp", 0, paused, false)

    /** The action a button carries: a service intent's own, or the trampoline's extra. Null for a button that is neither. */
    fun carriedAction(a: Notification.Action): String? {
        val saved = shadowOf(a.actionIntent).savedIntent
        return saved.action ?: saved.getStringExtra(LockScreenActions.EXTRA_ACTION)
    }

    fun isTrampoline(a: Notification.Action): Boolean {
        val p = shadowOf(a.actionIntent)
        return p.isActivityIntent && p.savedIntent.component?.className == UnlockThenActActivity::class.java.name
    }

    fun all(): List<Notification> = listOf(carrier(), carrierPaused(), voip(), voip(paused = true))
}

/**
 * Every Stop, Pause and Resume button the four notices carry: carrier running (Pause, Stop), carrier paused (Resume, Stop),
 * app call running (Pause, Stop), app call paused (Resume, Stop). Eight buttons, all six actions; a duplicate or a missing one fails.
 */
private val EXPECTED_BUTTONS: List<String> = listOf(
    RecordingForegroundService.ACTION_PAUSE_RECORDING, RecordingForegroundService.ACTION_STOP_RECORDING,
    RecordingForegroundService.ACTION_RESUME_RECORDING, RecordingForegroundService.ACTION_STOP_RECORDING,
    DaemonKeepAliveService.ACTION_VOIP_PAUSE, DaemonKeepAliveService.ACTION_VOIP_STOP,
    DaemonKeepAliveService.ACTION_VOIP_RESUME, DaemonKeepAliveService.ACTION_VOIP_STOP,
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LockScreenNoticeApi30Test {

    @Test
    fun `on API 30 the six buttons open the unlock step and never reach a service directly`() {
        val seen = mutableListOf<String?>()
        LockScreenNoticeProbe.all().flatMap { it.actions.toList() }.forEach { a ->
            val action = LockScreenNoticeProbe.carriedAction(a)
            if (LockScreenActions.requiresUnlock(action)) {
                seen += action
                assertTrue("$action must open the unlock step", LockScreenNoticeProbe.isTrampoline(a))
                val saved = shadowOf(a.actionIntent).savedIntent
                assertEquals(null, saved.action)
                assertEquals(action, saved.getStringExtra(LockScreenActions.EXTRA_ACTION))
                assertTrue(saved.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            }
        }
        assertEquals(EXPECTED_BUTTONS.sorted(), seen.sortedBy { it })
    }

    @Test
    fun `on API 30 mark stays one tap to its service`() {
        val marks = LockScreenNoticeProbe.all().flatMap { it.actions.toList() }.filter {
            LockScreenNoticeProbe.carriedAction(it).let { a ->
                a == RecordingForegroundService.ACTION_FLAG_MOMENT || a == DaemonKeepAliveService.ACTION_VOIP_FLAG_MOMENT
            }
        }
        assertTrue(marks.isNotEmpty())
        marks.forEach {
            assertFalse(LockScreenNoticeProbe.isTrampoline(it))
            assertTrue(shadowOf(it.actionIntent).isServiceIntent)
        }
    }

    @Test
    fun `two buttons never share a pending intent`() {
        val stopA = LockScreenNoticeProbe.carrier().actions.first { LockScreenNoticeProbe.carriedAction(it) == RecordingForegroundService.ACTION_STOP_RECORDING }
        val pause = LockScreenNoticeProbe.carrier().actions.first { LockScreenNoticeProbe.carriedAction(it) == RecordingForegroundService.ACTION_PAUSE_RECORDING }
        assertFalse(shadowOf(stopA.actionIntent).requestCode == shadowOf(pause.actionIntent).requestCode)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LockScreenNoticeApi33Test {

    @Test
    fun `on API 33 the six buttons target their service and ask Android for the unlock`() {
        val seen = mutableListOf<String?>()
        LockScreenNoticeProbe.all().flatMap { it.actions.toList() }.forEach { a ->
            val action = LockScreenNoticeProbe.carriedAction(a)
            val needs = LockScreenActions.requiresUnlock(action)
            assertEquals("$action authentication flag", needs, a.isAuthenticationRequired)
            if (needs) {
                seen += action
                assertFalse(LockScreenNoticeProbe.isTrampoline(a))
                val saved = shadowOf(a.actionIntent).savedIntent
                assertEquals(LockScreenActions.serviceOf(action)?.name, saved.component?.className)
                assertTrue(saved.getBooleanExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION, false))
                assertFalse(saved.hasExtra(LockScreenActions.EXTRA_VIA_UNLOCK))
            }
        }
        assertEquals(EXPECTED_BUTTONS.sorted(), seen.sortedBy { it })
    }

    @Test
    fun `mark is not flagged for the unlock on API 33`() {
        val mark = LockScreenNoticeProbe.carrier().actions.first { LockScreenNoticeProbe.carriedAction(it) == RecordingForegroundService.ACTION_FLAG_MOMENT }
        assertFalse(mark.isAuthenticationRequired)
        assertFalse(shadowOf(mark.actionIntent).savedIntent.hasExtra(LockScreenActions.EXTRA_FROM_NOTIFICATION))
        assertNotNull(shadowOf(mark.actionIntent).savedIntent.component)
    }
}
