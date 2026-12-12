/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/** What the player says about itself to the audio system: a recording is speech played as media (GitHub #96). */
internal val PLAYBACK_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

/** Audio focus for the playback player. A seam for tests; [AndroidPlaybackFocus] in the app. Main thread only. */
interface PlaybackFocus {
    /** Asks for focus. True only when it was granted now; a refusal or a delayed grant is false. [onChange] gets every later focus change. */
    fun request(onChange: (Int) -> Unit): Boolean

    /** Gives focus back. Safe when none is held. */
    fun abandon()
}

/** Tells the player when the audio route is about to become loud (headphones unplugged, Bluetooth gone). A seam for tests. */
interface NoisyWatcher {
    /** Starts watching; a second call while watching changes nothing. */
    fun start(onNoisy: () -> Unit)

    /** Stops watching and releases the receiver. Safe when not watching. */
    fun stop()
}

class AndroidPlaybackFocus(context: Context) : PlaybackFocus {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var current: AudioFocusRequest? = null

    override fun request(onChange: (Int) -> Unit): Boolean {
        abandon()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(PLAYBACK_AUDIO_ATTRIBUTES)
            .setOnAudioFocusChangeListener({ change -> onChange(change) }, Handler(Looper.getMainLooper()))
            .build()
        val granted = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        current = if (granted) request else null
        return granted
    }

    override fun abandon() {
        val held = current ?: return
        current = null
        audioManager.abandonAudioFocusRequest(held)
    }
}

class AndroidNoisyWatcher(context: Context) : NoisyWatcher {
    private val appContext = context.applicationContext
    private var receiver: BroadcastReceiver? = null

    override fun start(onNoisy: () -> Unit) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onNoisy()
            }
        }
        ContextCompat.registerReceiver(appContext, r, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = r
    }

    override fun stop() {
        val r = receiver ?: return
        receiver = null
        runCatching { appContext.unregisterReceiver(r) }
    }
}
