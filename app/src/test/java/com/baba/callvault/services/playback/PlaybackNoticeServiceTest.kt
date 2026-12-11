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

    /** The phone's audio mode, as the A12+ listener reports it (device test 12.1.13). */
    private class FakeGate : CallAudioGate {
        var current = android.media.AudioManager.MODE_NORMAL
        var onChange: ((Int) -> Unit)? = null
        override fun mode() = current
        override val canListen: Boolean get() = true
        override fun listen(onChange: (Int) -> Unit): AutoCloseable {
            this.onChange = onChange
            return AutoCloseable { this.onChange = null }
        }
        fun change(mode: Int) { current = mode; onChange?.invoke(mode); ShadowLooper.idleMainLooper() }
    }

    private val gate = FakeGate()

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

    // ---- device test 2026-12-08 (fix-96-device) ----

    private fun advertises(service: PlaybackNoticeService, action: Long): Boolean = (service.lastPlaybackState!!.actions and action) != 0L

    @Test
    fun f2_with_the_app_lock_on_a_paused_session_advertises_neither_play_nor_play_pause_until_the_app_is_usable() {
        lockOn = true
        play()
        val service = started().get()
        assertTrue("playing: Pause is drawn from PLAY_PAUSE", advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
        PlaybackSession.pause()
        // A16 SystemUI draws Play from PLAY or PLAY_PAUSE (MediaActions.includesAction): both must be gone.
        assertFalse("no PLAY", advertises(service, PlaybackState.ACTION_PLAY))
        assertFalse("no PLAY_PAUSE", advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
        assertTrue("Stop stays", advertises(service, PlaybackState.ACTION_STOP))
        PlaybackSession.setAppState(visible = true, unlocked = true)
        assertTrue("usable again: Play is back", advertises(service, PlaybackState.ACTION_PLAY))
        assertTrue(advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
    }

    @Test
    fun f2_a_locked_phone_advertises_no_play_pause_while_paused_and_it_comes_back_after_the_unlock() {
        play()
        val service = started().get()
        PlaybackSession.pause()
        val keyguard = shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        PlaybackSession.republish()
        ShadowLooper.idleMainLooper()
        assertFalse(advertises(service, PlaybackState.ACTION_PLAY))
        assertFalse(advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
        keyguard.setKeyguardLocked(false)
        PlaybackSession.republish()
        ShadowLooper.idleMainLooper()
        assertTrue(advertises(service, PlaybackState.ACTION_PLAY))
        assertTrue(advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
    }

    @Test
    fun f3_a_play_refused_during_a_call_keeps_the_paused_notice_with_the_waits_line_and_play_returns_after_the_call() {
        play()
        val service = started().get()
        gate.change(android.media.AudioManager.MODE_RINGTONE)
        assertEquals("the ring paused it", Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        gate.change(android.media.AudioManager.MODE_IN_CALL)
        service.sessionCallback.onPlay()
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertFalse("the service and its session stay", shadowOf(service).isStoppedBySelf)
        val n = notice()
        assertNotNull("the notice stays (design 12.1.13)", n)
        assertEquals("paused, so it can be swiped", 0, n!!.flags and Notification.FLAG_ONGOING_EVENT)
        assertFalse("left the foreground again", shadowOf(service).isLastForegroundNotificationAttached)
        assertEquals("Playback waits until the call is over", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(PlaybackState.STATE_PAUSED, service.lastPlaybackState!!.state)
        gate.change(android.media.AudioManager.MODE_NORMAL)
        assertTrue("after the call Play is offered again", advertises(service, PlaybackState.ACTION_PLAY))
        service.sessionCallback.onPlay()
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun f1_a_paused_session_with_the_app_off_screen_ends_itself_after_ten_minutes() {
        play()
        val service = started().get()
        PlaybackSession.setAppState(visible = false, unlocked = false)
        PlaybackSession.pause()
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS - 1_000, TimeUnit.MILLISECONDS)
        assertNotNull("still there just before the limit", notice())
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        val positionBefore = PlaybackSession.controller.state.value.positionMs
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        // Review rv-fix-96-device M1: only the notice and media session end; the player keeps its place for the app.
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        assertEquals(positionBefore, PlaybackSession.controller.state.value.positionMs)
        assertNull(notice())
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(lines.toString(), lines.contains("playback: notice ended, paused with CallVault off screen for 10 minutes"))
        assertTrue(lines.toString(), lines.contains("playback notice: ended (PAUSED_UNSEEN)"))
    }

    @Test
    fun f1_the_paused_timer_does_not_run_while_the_app_is_on_screen_and_restarts_when_it_leaves() {
        play()
        started()
        PlaybackSession.setAppState(visible = true, unlocked = true)
        PlaybackSession.pause()
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS + 60_000, TimeUnit.MILLISECONDS)
        assertEquals("on screen: the app is the UI", Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        PlaybackSession.setAppState(visible = false, unlocked = false)
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS - 1_000, TimeUnit.MILLISECONDS)
        assertEquals("counted from leaving the screen", Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertNull("ended once off screen for the full time", notice())
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun f1_playing_again_cancels_the_paused_timer() {
        // An hour-long track, so the end of the track (which pauses) does not fall inside the wait.
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(3_600_000, 0))
        play()
        val service = started().get()
        PlaybackSession.pause()
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS - 60_000, TimeUnit.MILLISECONDS)
        PlaybackSession.setAppState(visible = true, unlocked = true)
        service.sessionCallback.onPlay()
        PlaybackSession.setAppState(visible = false, unlocked = false)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS + 60_000, TimeUnit.MILLISECONDS)
        assertEquals("playing is never ended by the timer", Phase.PLAYING, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun f1_waiting_for_a_call_holds_the_paused_timer_until_the_call_ends() {
        play()
        started()
        gate.change(android.media.AudioManager.MODE_IN_CALL)
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS * 3, TimeUnit.MILLISECONDS)
        assertEquals("a long call does not take Play away", Phase.PAUSED, PlaybackSession.controller.state.value.phase)
        gate.change(android.media.AudioManager.MODE_NORMAL)
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS + 1_000, TimeUnit.MILLISECONDS)
        assertNull("counted from the end of the call", notice())
        assertEquals(Phase.PAUSED, PlaybackSession.controller.state.value.phase)
    }

    @Test
    fun f1_after_the_paused_timeout_play_in_the_app_resumes_from_the_same_place_and_brings_the_notice_back() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(3_600_000, 0))
        play()
        started()
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        PlaybackSession.setAppState(visible = false, unlocked = false)
        PlaybackSession.pause()
        val at = PlaybackSession.controller.state.value.positionMs
        ShadowLooper.idleMainLooper(PlaybackNoticeService.PAUSED_UNSEEN_END_MS + 1_000, TimeUnit.MILLISECONDS)
        assertNull(notice())
        assertNotNull("the name is kept for the list and the notice", PlaybackSession.playingRecordingName())
        var asked = 0
        PlaybackSession.startService = { asked++ }
        PlaybackSession.setAppState(visible = true, unlocked = true)
        PlaybackSession.resume(context)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        assertTrue("resumed from where it paused", PlaybackSession.controller.state.value.positionMs >= at)
        assertEquals("the notice service is asked for again", 1, asked)
        started()
        assertNotNull("the notice is back", notice())
    }

    @Test
    fun f4_every_notice_state_keeps_its_own_stop_action_for_oems_that_ignore_custom_actions() {
        lockOn = true
        play()
        val service = started().get()
        assertTrue("playing", shadowOf(service).lastForegroundNotification.actions.any { it.title.toString() == "Stop" })
        PlaybackSession.pause()
        assertTrue("paused, app lock on", notice()!!.actions.any { it.title.toString() == "Stop" })
        lockOn = false
        gate.change(android.media.AudioManager.MODE_IN_CALL)
        assertTrue("waits for the call", notice()!!.actions.any { it.title.toString() == "Stop" })
        assertEquals("no skip actions an OEM could draw in Stop's place", 0L,
            service.lastPlaybackState!!.actions and (PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS))
    }

    @Test
    fun f2_the_unlock_reaches_the_service_user_present_is_not_registered_as_not_exported() {
        // Android 14+ sends USER_PRESENT from SystemUI's own uid, so a RECEIVER_NOT_EXPORTED receiver never gets it (cv-a16,
        // 2026-12-09: broadcast history lists no CallVault receiver for it) and Play never came back after an unlock.
        play()
        started()
        val app = context as android.app.Application
        val forUnlock = shadowOf(app).registeredReceivers.filter { it.intentFilter.hasAction(Intent.ACTION_USER_PRESENT) }
        assertEquals("one receiver for the unlock", 1, forUnlock.size)
        assertEquals("not registered as not-exported", 0, forUnlock.single().flags and Context.RECEIVER_NOT_EXPORTED)
    }

    // ---- device test 2026-12-09 on the OP12 (fix-96-lock): pause, THEN lock ----

    private val keyguard get() = shadowOf(context.getSystemService(android.app.KeyguardManager::class.java))

    /** A screen broadcast as Android sends it; the main looper runs what it posts, without moving the clock. */
    private fun screen(action: String) {
        context.sendBroadcast(Intent(action))
        ShadowLooper.idleMainLooper()
    }

    private fun offersPlay(service: PlaybackNoticeService): Boolean =
        advertises(service, PlaybackState.ACTION_PLAY) || advertises(service, PlaybackState.ACTION_PLAY_PAUSE)

    /** No notice at all (withdrawn while paused on a locked phone) offers no Play either. */
    private fun noticeOffersPlay(): Boolean = notice()?.actions.orEmpty().any { it.title.toString() == "Play" }

    private fun lockLines() = lines.filter { it.startsWith("playback notice: lock screen") }

    private fun screenLines() = lines.filter { it.startsWith("playback notice: screen") }

    private fun pausedService(): PlaybackNoticeService {
        play()
        val service = started().get()
        PlaybackSession.pause()
        ShadowLooper.idleMainLooper()
        assertTrue("paused on an unlocked, lit phone: Play is offered", offersPlay(service))
        assertTrue(noticeOffersPlay())
        return service
    }

    @Test
    fun lock_pause_then_screen_off_withdraws_play_from_the_session_and_the_notice() {
        val service = pausedService()
        // The keyguard engages only after the lock delay, and isInteractive may still read true: the screen-off alone decides.
        screen(Intent.ACTION_SCREEN_OFF)
        assertFalse("no PLAY", advertises(service, PlaybackState.ACTION_PLAY))
        assertFalse("no PLAY_PAUSE", advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
        assertTrue("Stop stays", advertises(service, PlaybackState.ACTION_STOP))
        assertFalse("the notification has no Play action", noticeOffersPlay())
        assertEquals(screenLines().toString(), listOf("playback notice: screen SCREEN_OFF while PAUSED (keyguard UNLOCKED, Play offered: false)"), screenLines())
    }

    @Test
    fun lock_screen_on_with_the_keyguard_locked_still_offers_no_play_and_user_present_brings_it_back() {
        val service = pausedService()
        screen(Intent.ACTION_SCREEN_OFF)
        keyguard.setKeyguardLocked(true)
        screen(Intent.ACTION_SCREEN_ON)
        assertFalse("keyguard showing: still no Play", offersPlay(service))
        assertFalse(noticeOffersPlay())
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertFalse("the settle re-check agrees", offersPlay(service))
        keyguard.setKeyguardLocked(false)
        screen(Intent.ACTION_USER_PRESENT)
        assertTrue("unlocked: Play is back", advertises(service, PlaybackState.ACTION_PLAY))
        assertTrue(advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
        assertTrue(noticeOffersPlay())
        assertEquals(
            screenLines().toString(),
            listOf(
                "playback notice: screen SCREEN_OFF while PAUSED (keyguard UNLOCKED, Play offered: false)",
                "playback notice: screen SCREEN_ON while PAUSED (keyguard LOCKED, Play offered: false)",
                "playback notice: screen USER_PRESENT while PAUSED (keyguard UNLOCKED, Play offered: true)",
            ),
            screenLines(),
        )
    }

    @Test
    fun lock_screen_on_with_no_keyguard_brings_play_back() {
        val service = pausedService()
        screen(Intent.ACTION_SCREEN_OFF)
        assertFalse(offersPlay(service))
        screen(Intent.ACTION_SCREEN_ON)
        assertTrue("no secure lock: Play is back at once", advertises(service, PlaybackState.ACTION_PLAY))
        assertTrue(noticeOffersPlay())
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertTrue("and stays after the re-check", advertises(service, PlaybackState.ACTION_PLAY))
        assertEquals("the re-check found nothing new, so it wrote no line", 2, screenLines().size)
    }

    @Test
    fun lock_a_keyguard_that_settles_after_screen_on_is_caught_by_the_re_check() {
        val service = pausedService()
        screen(Intent.ACTION_SCREEN_OFF)
        screen(Intent.ACTION_SCREEN_ON)
        assertTrue("the keyguard has not settled yet", advertises(service, PlaybackState.ACTION_PLAY))
        keyguard.setKeyguardLocked(true)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertFalse("the re-check a second later withdraws Play", offersPlay(service))
        assertFalse(noticeOffersPlay())
        assertEquals(screenLines().toString(), "playback notice: screen SCREEN_ON_RECHECK while PAUSED (keyguard LOCKED, Play offered: false)", screenLines().last())
    }

    @Test
    fun lock_the_re_check_is_cancelled_when_the_session_ends() {
        val service = pausedService()
        screen(Intent.ACTION_SCREEN_OFF)
        screen(Intent.ACTION_SCREEN_ON)
        PlaybackSession.stop(PlaybackSession.StopReason.USER)
        ShadowLooper.idleMainLooper()
        assertTrue(shadowOf(service).isStoppedBySelf)
        keyguard.setKeyguardLocked(true)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals("no re-check ran after the end", 2, screenLines().size)
        assertNull("nothing drew the notice back", notice())
    }

    @Test
    fun lock_playing_then_screen_off_still_offers_pause() {
        play()
        val service = started().get()
        screen(Intent.ACTION_SCREEN_OFF)
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        assertTrue("Pause", advertises(service, PlaybackState.ACTION_PAUSE))
        assertTrue("the play/pause button draws Pause", advertises(service, PlaybackState.ACTION_PLAY_PAUSE))
        assertTrue(screenLines().toString(), screenLines().single().contains("SCREEN_OFF while PLAYING"))
    }

    @Test
    fun lock_screen_events_reach_the_service_none_is_registered_as_not_exported() {
        play()
        started()
        val app = context as android.app.Application
        listOf(Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT).forEach { action ->
            val receivers = shadowOf(app).registeredReceivers.filter { it.intentFilter.hasAction(action) }
            assertEquals("one receiver for $action", 1, receivers.size)
            assertEquals("$action not registered as not-exported", 0, receivers.single().flags and Context.RECEIVER_NOT_EXPORTED)
        }
    }
    // ---- owner, OP12 2026-12-09: no media card at all on the lock screen while paused ----

    @Test
    fun lockhide_paused_then_screen_off_withdraws_the_notice_and_deactivates_the_session() {
        val service = pausedService()
        assertEquals(true, service.lastSessionActive)
        screen(Intent.ACTION_SCREEN_OFF)
        assertNull("no notice, so no lock-screen media card", notice())
        assertEquals("the media session is inactive", false, service.lastSessionActive)
        assertFalse("the service stays for the unlock", shadowOf(service).isStoppedBySelf)
        assertEquals(lockLines().toString(), listOf("playback notice: lock screen, paused: notice withdrawn, media session inactive (screen off: true, keyguard UNLOCKED)"), lockLines())
    }

    @Test
    fun lockhide_stays_hidden_while_the_keyguard_shows_and_comes_back_on_unlock() {
        val service = pausedService()
        screen(Intent.ACTION_SCREEN_OFF)
        keyguard.setKeyguardLocked(true)
        screen(Intent.ACTION_SCREEN_ON)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertNull("lit but locked: still no card", notice())
        assertEquals(false, service.lastSessionActive)
        keyguard.setKeyguardLocked(false)
        screen(Intent.ACTION_USER_PRESENT)
        assertNotNull("unlocked: the notice is back", notice())
        assertTrue(noticeOffersPlay())
        assertEquals("the session is active again", true, service.lastSessionActive)
        assertEquals(
            lockLines().toString(),
            listOf(
                "playback notice: lock screen, paused: notice withdrawn, media session inactive (screen off: true, keyguard UNLOCKED)",
                "playback notice: lock screen: notice and media session back (while PAUSED, keyguard UNLOCKED)",
            ),
            lockLines(),
        )
    }

    @Test
    fun lockhide_playing_on_the_lock_screen_keeps_the_card_and_pause_there_withdraws_it() {
        play()
        val service = started().get()
        screen(Intent.ACTION_SCREEN_OFF)
        keyguard.setKeyguardLocked(true)
        screen(Intent.ACTION_SCREEN_ON)
        assertNotNull("playing: the card with Pause and Stop stays", notice())
        assertEquals(true, service.lastSessionActive)
        assertTrue(advertises(service, PlaybackState.ACTION_PAUSE))
        assertTrue("nothing hidden while playing", lockLines().isEmpty())
        service.sessionCallback.onPause()
        ShadowLooper.idleMainLooper()
        assertNull("paused on the lock screen: the card goes", notice())
        assertEquals(false, service.lastSessionActive)
    }

    @Test
    fun lockhide_resuming_from_the_app_restores_the_notice_and_the_session() {
        val service = pausedService()
        screen(Intent.ACTION_SCREEN_OFF)
        assertNull(notice())
        // The screen comes on without a keyguard and the app plays at once (no USER_PRESENT on a phone with no secure lock).
        PlaybackSession.resume(context)
        settle()
        assertEquals(Phase.PLAYING, PlaybackSession.controller.state.value.phase)
        assertNotNull("playing again: the notice is back", shadowOf(service).lastForegroundNotification)
        assertEquals(true, service.lastSessionActive)
        assertEquals(lockLines().toString(), "playback notice: lock screen: notice and media session back (while PLAYING, keyguard UNLOCKED)", lockLines().last())
    }

    @Test
    fun lockhide_a_session_that_waits_for_a_call_keeps_its_notice_on_the_lock_screen() {
        play()
        val service = started().get()
        gate.change(android.media.AudioManager.MODE_IN_CALL)
        assertTrue(PlaybackSession.controller.state.value.blockedByCall)
        screen(Intent.ACTION_SCREEN_OFF)
        assertNotNull("during a call nothing changes", notice())
        assertEquals(true, service.lastSessionActive)
        assertTrue(lockLines().isEmpty())
    }
}
