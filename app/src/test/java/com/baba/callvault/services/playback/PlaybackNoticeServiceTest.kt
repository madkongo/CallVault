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
import android.content.pm.ServiceInfo
import android.content.res.AssetFileDescriptor
import android.media.session.PlaybackState
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.ui.navigation.OpenRecordingRequest
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.viewmodels.NoisyWatcher
import com.baba.callvault.ui.viewmodels.PlaybackFocus
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import com.baba.callvault.utils.PlaybackLog
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * GitHub #96 / BabApps #536: the notice's service. H2 above all: every start calls startForeground first, so a stop that
 * races the start can never crash the process that hosts the keep-alive and the recorder.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackNoticeServiceTest {

    // PlaybackSession can open the catalog; these tests replace that watch, but the isolation guard wants the rule on any test that touches it.
    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val uri: Uri = Uri.parse("content://recordings/service.ogg")
    private val name = "20260901_143200.000+0300_out_5551234.m4a"
    private val lines = mutableListOf<String>()
    private var lockOn = false
    private var openFails = false

    private val focus = object : PlaybackFocus {
        override fun request(onChange: (Int) -> Unit) = true
        override fun abandon() = Unit
    }

    @Before
    fun setUp() {
        PlaybackSession.resetForTest()
        PlaybackSession.scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        PlaybackSession.isLockOn = { lockOn }
        PlaybackSession.startService = { }
        PlaybackSession.labelFor = { _, _ -> "Dana" }
        PlaybackSession.catalogWatch = { emptyFlow() }
        PlaybackLog.sink = { _, line: SafeLine -> lines += line.render() }
        val file = File.createTempFile("service", ".ogg").apply { deleteOnExit() }
        PlaybackSession.installForTest(
            RecordingPlaybackController(
                scope = CoroutineScope(dispatcher + SupervisorJob()),
                opener = RecordingPlaybackController.DescriptorOpener { _, _, _ ->
                    if (openFails) throw FileNotFoundException()
                    AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
                },
                binder = RecordingPlaybackController.SourceBinder { player, _ -> player.setDataSource(context, uri) },
                ioDispatcher = dispatcher,
                note = { _, line: SafeLine -> lines += line.render() },
                focusFor = { focus },
                noisyFor = { object : NoisyWatcher { override fun start(onNoisy: () -> Unit) = Unit; override fun stop() = Unit } },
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

    private fun play() {
        PlaybackSession.play(context, name, uri)
        settle()
    }

    private fun started(): ServiceController<PlaybackNoticeService> =
        Robolectric.buildService(PlaybackNoticeService::class.java, Intent(context, PlaybackNoticeService::class.java)).create().startCommand(0, 1)

    private fun notice(): Notification? = shadowOf(manager).getNotification(PlaybackNotice.ID)

    @Test
    fun a_start_with_nothing_playing_still_calls_startForeground_first_then_stops_without_a_crash() {
        val controller = started()
        val shadow = shadowOf(controller.get())
        assertEquals("startForeground was called first", PlaybackNotice.ID, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isStoppedBySelf)
        assertNull("and the notice is gone", notice())
        assertTrue(lines.toString(), lines.contains("playback notice: ended (BEFORE_START)"))
    }

    @Test
    fun a_start_when_the_open_already_failed_calls_startForeground_first_then_stops() {
        openFails = true
        play()
        assertEquals(Phase.ERROR, PlaybackSession.controller.state.value.phase)
        val controller = started()
        assertEquals(PlaybackNotice.ID, shadowOf(controller.get()).lastForegroundNotificationId)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertTrue(lines.toString(), lines.contains("playback notice: ended (ERROR)"))
        assertEquals("the controller stays in ERROR: Repair card, row text, prune and retry need it", Phase.ERROR, PlaybackSession.controller.state.value.phase)
        assertNull(notice())
    }

    @Test
    fun an_open_failure_while_the_service_runs_ends_only_the_notice_and_a_retry_plays() {
        openFails = true
        PlaybackSession.play(context, name, uri)
        val service = started().get()
        assertEquals("loading: the service is up and watching", Phase.LOADING, PlaybackSession.controller.state.value.phase)
        settle()
        assertEquals("the controller stays in ERROR", Phase.ERROR, PlaybackSession.controller.state.value.phase)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(notice())
        openFails = false
        PlaybackSession.resume(context)
        settle()
        assertEquals("resume from ERROR reloads", Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun stop_then_play_before_the_first_start_still_shows_the_notice() {
        play()
        val controller = Robolectric.buildService(PlaybackNoticeService::class.java, Intent(context, PlaybackNoticeService::class.java)).create()
        val shadow = shadowOf(controller.get())
        PlaybackSession.stop(PlaybackSession.StopReason.USER)
        play()
        controller.startCommand(0, 1)
        assertFalse("the new playback keeps its service", shadow.isStoppedBySelf)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        assertEquals(PlaybackNotice.ID, shadow.lastForegroundNotificationId)
        assertNotNull(notice())
    }

    @Test
    fun a_refused_startForeground_while_playing_pauses_and_removes_the_notice() {
        play()
        val controller = Robolectric.buildService(PlaybackNoticeService::class.java, Intent(context, PlaybackNoticeService::class.java)).create()
        val service = controller.get()
        service.foregroundCall = { _, _, _ -> throw IllegalStateException("not allowed from the background") }
        controller.startCommand(0, 1)
        assertEquals("audio never goes on without the foreground state", Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(notice())
        assertTrue(lines.toString(), lines.any { it.contains("could not bring the service to the foreground") })
    }

    @Test
    fun a_screen_that_is_off_hides_the_name_even_before_the_keyguard_locks() {
        play()
        shadowOf(context.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(false)
        val service = started().get()
        assertEquals("Call recording", shadowOf(service).lastForegroundNotification.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun a_stop_that_arrives_before_the_first_start_waits_for_startForeground() {
        play()
        val controller = Robolectric.buildService(PlaybackNoticeService::class.java, Intent(context, PlaybackNoticeService::class.java)).create()
        val shadow = shadowOf(controller.get())
        PlaybackSession.stop(PlaybackSession.StopReason.USER)
        assertFalse("no stopSelf before startForeground (that is the process crash)", shadow.isStoppedBySelf)
        controller.startCommand(0, 1)
        assertEquals(PlaybackNotice.ID, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isStoppedBySelf)
    }

    @Test
    fun playing_is_a_mediaPlayback_foreground_notice_with_pause_and_stop() {
        play()
        val service = started().get()
        val shadow = shadowOf(service)
        assertEquals(PlaybackNotice.ID, shadow.lastForegroundNotificationId)
        val declared = context.packageManager.getServiceInfo(android.content.ComponentName(context, PlaybackNoticeService::class.java), 0)
        assertEquals("the type the manifest declares for startForeground", ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, declared.foregroundServiceType)
        val n = shadow.lastForegroundNotification
        assertEquals(listOf("Pause", "Stop"), n.actions.map { it.title.toString() })
        assertEquals("Dana", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("Call recording", n.publicVersion.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun pausing_detaches_and_reposts_a_notice_that_can_be_swiped_and_swiping_it_stops() {
        play()
        val service = started().get()
        PlaybackSession.pause()
        val n = notice()!!
        assertEquals("not ongoing: swipeable (M2)", 0, n.flags and Notification.FLAG_ONGOING_EVENT)
        assertFalse(shadowOf(service).isLastForegroundNotificationAttached)
        assertEquals(listOf("Play", "Stop"), n.actions.map { it.title.toString() })
        assertEquals(PlaybackNotice.ACTION_STOP, shadowOf(n.deleteIntent).savedIntent.action)
    }

    @Test
    fun stop_from_paused_cancels_the_detached_notice() {
        play()
        val service = started().get()
        PlaybackSession.pause()
        assertNotNull(notice())
        PlaybackSession.command(PlaybackSession.Command.STOP, PlaybackSession.Source.NOTIFICATION)
        assertNull("cancel(4755) always (M2)", notice())
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
    }

    private fun assertStoppedBy(stopIt: (PlaybackNoticeService) -> Unit) {
        play()
        val service = started().get()
        stopIt(service)
        assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(notice())
    }

    @Test
    fun the_stop_custom_action_stops() {
        assertStoppedBy { it.sessionCallback.onCustomAction(PlaybackNotice.CUSTOM_STOP, null) }
    }

    @Test
    fun onStop_from_a_dismissed_media_card_stops() {
        assertStoppedBy { it.sessionCallback.onStop() }
    }

    @Test
    fun swiping_the_app_from_recents_stops() {
        assertStoppedBy { it.onTaskRemoved(null) }
    }

    private fun assertOnlyTheStopCustomAction(service: PlaybackNoticeService, label: String) {
        val state = service.lastPlaybackState!!
        assertEquals(label, listOf(PlaybackNotice.CUSTOM_STOP), state.customActions.map { it.action })
        assertEquals(label, 0L, state.actions and (PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS))
    }

    @Test
    fun the_playback_state_carries_the_stop_custom_action_in_every_phase_and_no_skip_actions() {
        play()
        val service = started().get()
        assertOnlyTheStopCustomAction(service, "playing")
        PlaybackSession.pause()
        assertOnlyTheStopCustomAction(service, "paused")
        lockOn = true
        PlaybackSession.republish()
        assertOnlyTheStopCustomAction(service, "paused, app lock on")
    }

    @Test
    fun with_the_app_lock_on_the_paused_notice_has_a_generic_title_and_no_play() {
        lockOn = true
        play()
        val service = started().get()
        assertEquals("Call recording", shadowOf(service).lastForegroundNotification.extras.getString(Notification.EXTRA_TITLE))
        PlaybackSession.pause()
        val n = notice()!!
        assertEquals(listOf("Stop"), n.actions.map { it.title.toString() })
        assertFalse((service.lastPlaybackState!!.actions and PlaybackState.ACTION_PLAY) != 0L)
    }

    @Test
    fun the_body_tap_and_the_session_activity_open_that_recording_single_top() {
        play()
        val service = started().get()
        val intent = shadowOf(shadowOf(service).lastForegroundNotification.contentIntent).savedIntent
        assertEquals(name, intent.getStringExtra(OpenRecordingRequest.EXTRA))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    @Test
    fun a_position_tick_does_not_repost_the_notice() {
        play()
        val service = started().get()
        val shadow = shadowOf(service)
        val before = shadow.lastForegroundNotification
        PlaybackSession.controller.syncPosition()
        PlaybackSession.controller.syncPosition()
        assertTrue("same notice object: nothing was republished", before === shadow.lastForegroundNotification)
    }

    @Test
    fun the_system_stopping_the_service_ends_playback_and_removes_the_notice() {
        play()
        val controller = started()
        PlaybackSession.pause()
        assertNotNull(notice())
        controller.destroy()
        assertEquals(Phase.IDLE, PlaybackSession.controller.state.value.phase)
        assertNull(notice())
        assertTrue(lines.toString(), lines.contains("playback notice: ended (SERVICE_DESTROYED)"))
    }
}
