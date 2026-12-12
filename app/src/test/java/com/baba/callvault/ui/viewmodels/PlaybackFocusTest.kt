/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.media.AudioManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** GitHub #96: playback asks for audio focus, pauses when it is lost (a call, another app) and when the headphones go. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackFocusTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri: Uri = Uri.parse("content://recordings/focus.ogg")
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)

    private class FakeFocus(var grant: Boolean = true) : PlaybackFocus {
        var requests = 0
        var abandons = 0
        var held = false
        var onChange: ((Int) -> Unit)? = null
        override fun request(onChange: (Int) -> Unit): Boolean {
            requests++
            this.onChange = onChange
            held = grant
            return grant
        }
        override fun abandon() { abandons++; held = false }
    }

    private class FakeNoisy : NoisyWatcher {
        var starts = 0
        var stops = 0
        var registered = false
        var onNoisy: (() -> Unit)? = null
        override fun start(onNoisy: () -> Unit) { starts++; registered = true; this.onNoisy = onNoisy }
        override fun stop() { stops++; registered = false }
    }

    private val focus = FakeFocus()
    private val noisy = FakeNoisy()
    private val lines = mutableListOf<String>()

    private fun controller(): RecordingPlaybackController {
        val file = File.createTempFile("focus", ".ogg").apply { deleteOnExit() }
        return RecordingPlaybackController(
            scope = CoroutineScope(dispatcher + SupervisorJob()),
            opener = RecordingPlaybackController.DescriptorOpener { _, _, _ ->
                AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            },
            binder = RecordingPlaybackController.SourceBinder { player, _ -> player.setDataSource(context, uri) },
            ioDispatcher = dispatcher,
            note = { _, line: SafeLine -> lines += line.render() },
            focusFor = { focus },
            noisyFor = { noisy },
        )
    }

    private fun playing(durationMs: Int = 60_000): RecordingPlaybackController {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), ShadowMediaPlayer.MediaInfo(durationMs, 0))
        val c = controller()
        c.play(context, uri)
        scheduler.runCurrent()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        return c
    }

    @Test
    fun starting_asks_for_focus_once_and_watches_for_noisy() {
        val c = playing()
        assertEquals(Phase.PLAYING, c.state.value.phase)
        assertEquals(1, focus.requests)
        assertEquals(1, noisy.starts)
        assertTrue(noisy.registered)
    }

    @Test
    fun every_kind_of_focus_loss_pauses_logs_once_and_gain_does_not_resume() {
        listOf(
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
        ).forEach { loss ->
            lines.clear()
            focus.requests = 0
            val c = playing()
            focus.onChange!!(loss)
            assertEquals("loss $loss", Phase.PAUSED, c.state.value.phase)
            assertEquals("loss $loss: one line", 1, lines.size)
            assertTrue(lines[0], lines[0].startsWith("playback: paused"))
            focus.onChange!!(AudioManager.AUDIOFOCUS_GAIN)
            assertEquals("the user resumes, not the focus", Phase.PAUSED, c.state.value.phase)
            c.stop()
        }
    }

    @Test
    fun a_refused_request_does_not_start_shows_paused_and_logs_once() {
        focus.grant = false
        val c = playing()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("playback: not started"))
        assertFalse("nothing to watch while not playing", noisy.registered)

        focus.grant = true
        c.resume()
        assertEquals(Phase.PLAYING, c.state.value.phase)
        assertTrue(noisy.registered)
    }

    @Test
    fun a_refused_resume_stays_paused_and_logs() {
        val c = playing()
        c.pause()
        lines.clear()
        focus.grant = false
        c.resume()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertEquals(1, lines.size)
    }

    @Test
    fun pause_abandons_focus_and_stops_the_noisy_watch() {
        val c = playing()
        c.pause()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertFalse(focus.held)
        assertFalse(noisy.registered)
        c.resume()
        assertEquals("resume asks again", 2, focus.requests)
        assertTrue(noisy.registered)
    }

    @Test
    fun stop_and_release_abandon_focus_and_unregister() {
        val a = playing()
        a.stop()
        assertFalse(focus.held)
        assertFalse(noisy.registered)

        val b = playing()
        assertTrue(focus.held)
        b.release()
        assertFalse(focus.held)
        assertFalse(noisy.registered)
    }

    @Test
    fun completion_abandons_focus_and_unregisters() {
        val c = playing(durationMs = 500)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertEquals(c.state.value.durationMs, c.state.value.positionMs)
        assertFalse(focus.held)
        assertFalse(noisy.registered)
    }

    @Test
    fun becoming_noisy_pauses_and_a_late_noisy_after_pause_changes_nothing() {
        val c = playing()
        noisy.onNoisy!!()
        assertEquals(Phase.PAUSED, c.state.value.phase)
        assertEquals(1, lines.size)
        assertFalse(noisy.registered)
        assertFalse(focus.held)
    }

    @Test
    fun a_focus_change_after_release_is_ignored() {
        val c = playing()
        val late = focus.onChange!!
        c.release()
        lines.clear()
        late(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(Phase.IDLE, c.state.value.phase)
        assertTrue(lines.isEmpty())
    }

    // The real wrappers, through Robolectric's AudioManager and broadcast shadows.

    @Test
    fun the_real_focus_wrapper_requests_gain_for_speech_and_forwards_changes() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val shadow = shadowOf(am)
        val wrapper = AndroidPlaybackFocus(context)
        var seen = -99
        assertTrue(wrapper.request { seen = it })
        val req = shadow.lastAudioFocusRequest!!.audioFocusRequest
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, req.focusGain)
        assertEquals(android.media.AudioAttributes.CONTENT_TYPE_SPEECH, req.audioAttributes.contentType)
        assertEquals(android.media.AudioAttributes.USAGE_MEDIA, req.audioAttributes.usage)
        shadow.lastAudioFocusRequest!!.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(AudioManager.AUDIOFOCUS_LOSS, seen)
        wrapper.abandon()
        assertNotNull(shadow.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun the_real_focus_wrapper_reports_a_refusal_and_a_delay_as_not_granted() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        assertFalse(AndroidPlaybackFocus(context).request { })
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        assertFalse(AndroidPlaybackFocus(context).request { })
    }

    @Test
    fun the_real_noisy_watch_fires_only_while_registered_and_never_leaks() {
        val app = context.applicationContext as android.app.Application
        val watcher = AndroidNoisyWatcher(context)
        var fired = 0
        val noisyIntent = Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        val before = shadowOf(app).registeredReceivers.size

        watcher.start { fired++ }
        watcher.start { fired++ } // a second start must not register a second receiver
        assertEquals(before + 1, shadowOf(app).registeredReceivers.size)
        app.sendBroadcast(noisyIntent)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, fired)

        watcher.stop()
        watcher.stop() // stopping twice must not throw
        assertEquals(before, shadowOf(app).registeredReceivers.size)
        app.sendBroadcast(noisyIntent)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, fired)
    }
}
