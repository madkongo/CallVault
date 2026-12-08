/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.merge.PlaybackStopHook
import com.baba.callvault.data.recordings.db.RecordingCopies
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.viewmodels.NoisyWatcher
import com.baba.callvault.ui.viewmodels.PlaybackFocus
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import com.baba.callvault.utils.PlaybackLog
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** GitHub #96 / BabApps #536: the process-owned player, its commands from outside, and every way it ends. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackSessionTest {

    // PlaybackSession can open the catalog; these tests replace that watch, but the isolation guard wants the rule on any test that touches it.
    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val name = "20260901_143200.000+0300_out_5551234.m4a"
    private val uri: Uri = Uri.parse("content://recordings/session.ogg")
    private val lines = mutableListOf<String>()
    private var lockOn = false

    private val focus = object : PlaybackFocus {
        override fun request(onChange: (Int) -> Unit) = true
        override fun abandon() = Unit
    }

    private class FakeGate : CallAudioGate {
        var otherCall = false
        override fun mode() = android.media.AudioManager.MODE_NORMAL
        override fun otherCallLive() = otherCall
    }

    private val gate = FakeGate()

    private class FakeHost(var accept: Boolean = true) : PlaybackSession.Host {
        val events = mutableListOf<String>()
        var phaseAtPromote: Phase? = null
        override fun promote(): Boolean {
            phaseAtPromote = PlaybackSession.controller.state.value.phase
            events += "promote"
            return accept
        }
        override fun end(reason: PlaybackSession.StopReason) {
            events += "end:$reason"
            PlaybackSession.detachHost(this)
        }
        override fun demote() {
            events += "demote"
        }
    }

    private var startedService = 0
    private var startThrows = false

    @Before
    fun setUp() {
        PlaybackSession.resetForTest()
        PlaybackSession.scope = CoroutineScope(dispatcher + SupervisorJob())
        PlaybackSession.isLockOn = { lockOn }
        PlaybackSession.startService = { startedService++; if (startThrows) throw IllegalStateException("not allowed") }
        PlaybackSession.labelFor = { _, _ -> "Dana" }
        PlaybackSession.catalogWatch = { emptyFlow() }
        PlaybackLog.sink = { _, line: SafeLine -> lines += line.render() }
        val file = File.createTempFile("session", ".ogg").apply { deleteOnExit() }
        PlaybackSession.installForTest(
            RecordingPlaybackController(
                scope = CoroutineScope(dispatcher + SupervisorJob()),
                opener = RecordingPlaybackController.DescriptorOpener { _, _, _ ->
                    AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
                },
                binder = RecordingPlaybackController.SourceBinder { player, _ -> player.setDataSource(context, uri) },
                ioDispatcher = dispatcher,
                note = { _, line: SafeLine -> lines += line.render() },
                focusFor = { focus },
                noisyFor = { object : NoisyWatcher { override fun start(onNoisy: () -> Unit) = Unit; override fun stop() = Unit } },
                callGateFor = { gate },
            ),
        )
        PlaybackSession.init(context)
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(60_000, 0))
    }

    @After
    fun tearDown() {
        PlaybackSession.resetForTest()
    }

    private fun settle() {
        scheduler.runCurrent()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
    }

    private fun playing() {
        PlaybackSession.play(context, name, uri)
        settle()
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    private fun pausedWithHost(): FakeHost {
        playing()
        PlaybackSession.pause()
        val host = FakeHost()
        PlaybackSession.attachHost(host)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        return host
    }

    @Test
    fun an_in_app_play_starts_the_service_while_the_app_is_on_screen() {
        PlaybackSession.setAppState(visible = true, unlocked = true)
        playing()
        assertEquals(1, startedService)
    }

    @Test
    fun a_play_from_outside_brings_the_service_to_the_foreground_before_it_resumes() {
        val host = pausedWithHost()
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.NOTIFICATION)
        assertEquals(listOf("promote"), host.events)
        assertEquals("promoted while still paused: foreground first, focus after", Phase.PAUSED, host.phaseAtPromote)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun a_refused_promote_means_no_resume_and_one_line() {
        val host = pausedWithHost()
        host.accept = false
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.MEDIA_SESSION)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertTrue(lines.toString(), lines.contains("playback notice: MEDIA_SESSION could not bring the service to the foreground; staying paused"))
    }

    @Test
    fun an_in_app_resume_from_paused_brings_the_detached_service_back() {
        val host = pausedWithHost()
        PlaybackSession.resume(context)
        assertEquals(listOf("promote"), host.events)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun with_the_app_lock_on_nothing_starts_from_outside_unless_the_app_is_on_screen_and_unlocked() {
        lockOn = true
        val host = pausedWithHost()
        PlaybackSession.setAppState(visible = false, unlocked = false)
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.NOTIFICATION)
        // Visible behind the lock prompt is not unlocked (review R2-L1).
        PlaybackSession.setAppState(visible = true, unlocked = false)
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.MEDIA_SESSION)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertTrue("no promote", host.events.isEmpty())
        assertEquals(2, lines.count { it.contains("refused from outside the app, the app lock is on") })
        PlaybackSession.setAppState(visible = true, unlocked = true)
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.NOTIFICATION)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    private fun setKeyguardLocked(locked: Boolean) {
        shadowOf(context.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(locked)
    }

    @Test
    fun with_the_app_lock_off_a_locked_phone_cannot_resume_from_the_media_controls_the_notice_or_a_headset() {
        // Security review 2.5.2, N1: the lock-screen carousel and a headset reach onPlay without unlocking.
        lockOn = false
        val host = pausedWithHost()
        setKeyguardLocked(true)
        try {
            PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.MEDIA_SESSION)
            PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.NOTIFICATION)
            assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
            assertTrue("no promote", host.events.isEmpty())
            assertEquals(2, lines.count { it.contains("refused from outside the app, the phone is locked") })
        } finally {
            setKeyguardLocked(false)
        }
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.MEDIA_SESSION)
        assertEquals("unlocked: Play works again", Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun pause_and_stop_still_work_while_the_phone_is_locked() {
        lockOn = false
        playing()
        val host = FakeHost()
        PlaybackSession.attachHost(host)
        setKeyguardLocked(true)
        try {
            PlaybackSession.command(PlaybackSession.Command.PAUSE, PlaybackSession.Source.MEDIA_SESSION)
            settle()
            assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
            PlaybackSession.command(PlaybackSession.Command.STOP, PlaybackSession.Source.MEDIA_SESSION)
            assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
        } finally {
            setKeyguardLocked(false)
        }
    }

    @Test
    fun stop_is_idempotent_and_ends_the_service_once() {
        val host = pausedWithHost()
        PlaybackSession.stop(PlaybackSession.StopReason.USER)
        PlaybackSession.stop(PlaybackSession.StopReason.SWIPE)
        assertEquals(listOf("end:USER"), host.events)
        assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
        assertEquals(1, lines.count { it.startsWith("playback notice: ended") })
    }

    @Test
    fun stop_with_nothing_playing_logs_nothing() {
        PlaybackSession.stop(PlaybackSession.StopReason.USER)
        assertTrue(lines.toString(), lines.none { it.startsWith("playback notice: ended") })
    }

    @Test
    fun when_the_service_cannot_start_and_the_app_leaves_the_screen_playback_pauses() {
        startThrows = true
        PlaybackSession.setAppState(visible = true, unlocked = true)
        playing()
        assertTrue(lines.toString(), lines.any { it.startsWith("playback notice: the service could not be started") })
        PlaybackSession.setAppState(visible = false, unlocked = true)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun a_working_service_lets_playback_go_on_when_the_app_leaves_the_screen() {
        PlaybackSession.setAppState(visible = true, unlocked = true)
        playing()
        PlaybackSession.setAppState(visible = false, unlocked = true)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    private fun row(vararg uris: Uri) = uris.map { RecordingCopies(name, it.toString(), null) }

    @Test
    fun a_playing_file_that_leaves_the_catalog_stops_playback_after_the_debounce() {
        PlaybackSession.onCopies(context, row(uri))
        playing()
        PlaybackSession.onCopies(context, emptyList())
        scheduler.advanceTimeBy(PlaybackSession.GONE_DEBOUNCE_MS - 1)
        scheduler.runCurrent()
        assertEquals("not yet", Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        scheduler.advanceTimeBy(2)
        scheduler.runCurrent()
        assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
        assertTrue(lines.toString(), lines.contains("playback: stopped, the recording left the library"))
    }

    @Test
    fun a_file_that_comes_back_within_the_debounce_keeps_playing() {
        PlaybackSession.onCopies(context, row(uri))
        playing()
        PlaybackSession.onCopies(context, emptyList())
        scheduler.advanceTimeBy(500)
        PlaybackSession.onCopies(context, row(uri))
        scheduler.advanceTimeBy(2_000)
        scheduler.runCurrent()
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun a_file_never_seen_in_the_catalog_is_never_judged_gone() {
        playing()
        PlaybackSession.onCopies(context, emptyList())
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun a_stop_scheduled_for_one_track_never_ends_the_next_one_the_user_plays() {
        val other = Uri.parse("content://recordings/other.ogg")
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, other), ShadowMediaPlayer.MediaInfo(60_000, 0))
        PlaybackSession.onCopies(context, row(uri, other))
        playing()
        PlaybackSession.onCopies(context, row(other)) // the playing one left
        scheduler.advanceTimeBy(400)
        PlaybackSession.play(context, name, other)
        settle()
        scheduler.advanceTimeBy(2_000)
        scheduler.runCurrent()
        assertEquals(other, PlaybackSession.controller.state.value.activeUri)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun the_merge_hook_stops_only_the_playing_recording_when_a_merge_consumes_it() = runBlocking {
        playing()
        PlaybackStopHook.beforeConsuming(context, listOf("other.m4a"))
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        PlaybackStopHook.beforeConsuming(context, listOf("other.m4a", name))
        assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
        assertTrue(lines.toString(), lines.contains("playback: stopped, the recording is being replaced by a merge"))
    }

    @Test
    fun a_press_that_reaches_a_new_process_only_clears_the_left_over_notice() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.notify(PlaybackNotice.ID, Notification.Builder(context, "playback").setSmallIcon(android.R.drawable.ic_media_play).build())
        assertNotNull(shadowOf(manager).getNotification(PlaybackNotice.ID))
        PlaybackActionReceiver().onReceive(context, Intent(PlaybackNotice.ACTION_PLAY))
        assertNull(shadowOf(manager).getNotification(PlaybackNotice.ID))
        assertFalse("nothing was played", PlaybackSession.controller.state.value.phase == Phase.PLAYING)
        assertTrue(lines.toString(), lines.contains("playback notice: a notice left by a dead process was removed"))
    }

    @Test
    fun the_label_is_resolved_off_the_tap_and_lands_in_the_ui() {
        PlaybackSession.play(context, name, uri)
        assertNull(PlaybackSession.ui.value.label)
        // The label job runs on IO; wait for it.
        val deadline = System.currentTimeMillis() + 5_000
        while (PlaybackSession.ui.value.label == null && System.currentTimeMillis() < deadline) {
            scheduler.runCurrent()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            Thread.sleep(20)
        }
        assertEquals("Dana", PlaybackSession.ui.value.label)
    }

    @Test
    fun a_refused_play_from_outside_leaves_the_foreground_but_keeps_the_paused_notice() {
        // Device test 12.1.13: ending the service here removed the notice and the session; design says they stay, paused.
        val host = pausedWithHost()
        gate.otherCall = true
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.NOTIFICATION)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertTrue(PlaybackSession.controller.state.value.blockedByCall)
        assertEquals(listOf("promote", "demote"), host.events)
    }

    @Test
    fun a_refused_in_app_resume_leaves_the_foreground_but_keeps_the_paused_notice() {
        val host = pausedWithHost()
        gate.otherCall = true
        PlaybackSession.resume(context)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertEquals(listOf("promote", "demote"), host.events)
    }

    @Test
    fun a_play_from_outside_that_works_leaves_the_service_up() {
        val host = pausedWithHost()
        PlaybackSession.command(PlaybackSession.Command.PLAY, PlaybackSession.Source.NOTIFICATION)
        assertEquals(listOf("promote"), host.events)
    }

    @Test
    fun a_refused_foreground_while_playing_pauses_logs_and_ends_the_service() {
        playing()
        val host = FakeHost()
        PlaybackSession.attachHost(host)
        PlaybackSession.foregroundRefused(PlaybackSession.Source.MEDIA_SESSION)
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertEquals(listOf("end:PLAY_REFUSED"), host.events)
        assertTrue(lines.toString(), lines.contains("playback notice: MEDIA_SESSION could not bring the service to the foreground; staying paused"))
    }

    @Test
    fun endNotice_ends_the_service_and_leaves_the_controller_alone() {
        val host = pausedWithHost()
        PlaybackSession.endNotice(PlaybackSession.StopReason.ERROR)
        assertEquals(listOf("end:ERROR"), host.events)
        assertEquals("the controller is not reset", Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertTrue(lines.toString(), lines.contains("playback notice: ended (ERROR)"))
    }
}
