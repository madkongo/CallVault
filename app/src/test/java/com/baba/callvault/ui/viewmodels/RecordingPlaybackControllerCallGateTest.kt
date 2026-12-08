/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.playback.CallAudioGate
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** GitHub #96 / BabApps #536, design §6 layer 2: a recording never plays while the audio mode says a call is on. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingPlaybackControllerCallGateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri: Uri = Uri.parse("content://recordings/gate.ogg")
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)

    private class FakeGate(var mode: Int = AudioManager.MODE_NORMAL, override val canListen: Boolean = true) : CallAudioGate {
        var listener: ((Int) -> Unit)? = null
        var closed = 0
        var otherCall = false
        override fun mode() = mode
        override fun otherCallLive() = otherCall
        override fun listen(onChange: (Int) -> Unit): AutoCloseable {
            listener = onChange
            return AutoCloseable { closed++; listener = null }
        }
    }

    private class FakeFocus : PlaybackFocus {
        var requests = 0
        override fun request(onChange: (Int) -> Unit): Boolean { requests++; return true }
        override fun abandon() = Unit
    }

    private val gate = FakeGate()
    private val focus = FakeFocus()
    private val lines = mutableListOf<String>()

    private fun controller(): RecordingPlaybackController {
        val file = File.createTempFile("gate", ".ogg").apply { deleteOnExit() }
        return RecordingPlaybackController(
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
        )
    }

    private fun played(): RecordingPlaybackController {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(60_000, 0))
        val c = controller()
        c.play(context, uri)
        scheduler.runCurrent()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        return c
    }

    @Test
    fun a_start_during_a_call_stays_paused_asks_for_no_focus_and_says_why() {
        gate.mode = AudioManager.MODE_IN_COMMUNICATION
        val c = played()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
        assertEquals("no focus was asked for", 0, focus.requests)
        assertEquals(listOf("playback: not played, the audio mode is ${AudioManager.MODE_IN_COMMUNICATION} (a call is on)"), lines)
    }

    @Test
    fun an_unreadable_mode_is_refused_too() {
        gate.mode = CallAudioGate.UNREADABLE
        val c = played()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
    }

    @Test
    fun resume_during_a_call_is_refused_and_after_the_call_it_plays() {
        val c = played()
        c.pause()
        gate.mode = AudioManager.MODE_IN_CALL
        c.resume()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
        gate.mode = AudioManager.MODE_NORMAL
        c.resume()
        assertEquals(Phase.PLAYING, c.state.value.phase)
        assertFalse(c.state.value.blockedByCall)
    }

    @Test
    fun a_mode_change_while_playing_pauses_logs_and_marks_blocked() {
        val c = played()
        assertEquals(Phase.PLAYING, c.state.value.phase)
        gate.listener!!(AudioManager.MODE_IN_COMMUNICATION)
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
        assertTrue(lines.toString(), lines.any { it.startsWith("playback: paused, the audio mode changed to") })
    }

    @Test
    fun the_mode_returning_to_normal_clears_the_wait_but_does_not_resume() {
        val c = played()
        gate.listener!!(AudioManager.MODE_IN_COMMUNICATION)
        gate.listener!!(AudioManager.MODE_NORMAL)
        assertFalse(c.state.value.blockedByCall)
        assertEquals("the user resumes, not the mode", Phase.PAUSED, c.state.value.phase)
    }

    @Test
    fun without_a_listener_a_recheck_clears_the_wait() {
        val noListen = FakeGate(AudioManager.MODE_IN_COMMUNICATION, canListen = false)
        val c = RecordingPlaybackController(
            scope = CoroutineScope(dispatcher + SupervisorJob()),
            opener = RecordingPlaybackController.DescriptorOpener { _, _, _ ->
                AssetFileDescriptor(ParcelFileDescriptor.open(File.createTempFile("gate-nl", ".ogg").apply { deleteOnExit() }, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            },
            binder = RecordingPlaybackController.SourceBinder { player, _ -> player.setDataSource(context, uri) },
            ioDispatcher = dispatcher,
            note = { _, _ -> },
            focusFor = { focus },
            callGateFor = { noListen },
        )
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(60_000, 0))
        c.play(context, uri)
        scheduler.runCurrent()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertTrue(c.state.value.blockedByCall)
        c.recheckCallGate()
        assertTrue("still in the call", c.state.value.blockedByCall)
        noListen.mode = AudioManager.MODE_NORMAL
        c.recheckCallGate()
        assertFalse(c.state.value.blockedByCall)
    }

    @Test
    fun stopping_closes_the_mode_listener() {
        val c = played()
        assertNotNull(gate.listener)
        c.stop()
        assertEquals(1, gate.closed)
    }

    @Test
    fun a_seek_bumps_the_epoch_and_a_position_tick_does_not() {
        val c = played()
        val before = c.state.value.seekEpoch
        c.syncPosition()
        assertEquals(before, c.state.value.seekEpoch)
        c.seekTo(10_000)
        assertEquals(before + 1, c.state.value.seekEpoch)
    }

    @Test
    fun a_normal_mode_voip_call_or_a_carrier_call_refuses_play_with_the_same_wording() {
        gate.otherCall = true
        val c = played()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
        assertEquals("no focus was asked for", 0, focus.requests)
        assertEquals(listOf("playback: not played, the audio mode is ${AudioManager.MODE_NORMAL} (a call is on)"), lines)
    }

    @Test
    fun resume_is_refused_while_another_call_is_live_and_works_when_it_ends() {
        val c = played()
        c.pause()
        gate.otherCall = true
        c.resume()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
        gate.otherCall = false
        c.resume()
        assertEquals(Phase.PLAYING, c.state.value.phase)
    }

    @Test
    fun a_mode_back_to_normal_offers_play_again_and_the_tap_still_re_runs_the_full_gate() {
        gate.otherCall = true
        val c = played()
        assertTrue(c.state.value.blockedByCall)
        gate.listener!!(AudioManager.MODE_NORMAL)
        assertFalse("the one NORMAL event clears the wait even while the call is still tracked", c.state.value.blockedByCall)
        c.resume()
        assertEquals("a tap while still tracked is refused", Phase.PAUSED, c.state.value.phase)
        assertTrue(c.state.value.blockedByCall)
        gate.otherCall = false
        c.resume()
        assertEquals(Phase.PLAYING, c.state.value.phase)
    }

    @Test
    fun a_failed_bind_releases_the_player_it_built() {
        val built = mutableListOf<android.media.MediaPlayer>()
        val c = RecordingPlaybackController(
            scope = CoroutineScope(dispatcher + SupervisorJob()),
            opener = RecordingPlaybackController.DescriptorOpener { _, _, _ ->
                AssetFileDescriptor(ParcelFileDescriptor.open(File.createTempFile("gate-bf", ".ogg").apply { deleteOnExit() }, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            },
            binder = RecordingPlaybackController.SourceBinder { player, _ -> built += player; throw java.io.IOException("bad file") },
            ioDispatcher = dispatcher,
            note = { _, _ -> },
            focusFor = { focus },
            callGateFor = { gate },
        )
        c.play(context, uri)
        scheduler.runCurrent()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals(Phase.ERROR, c.state.value.phase)
        assertEquals(1, built.size)
        assertEquals("the half-built player is released", ShadowMediaPlayer.State.END, org.robolectric.Shadows.shadowOf(built[0]).state)
    }
}
