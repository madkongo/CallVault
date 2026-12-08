/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.content.Context
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Design §6 layer 2: a recording never plays while the phone's audio mode says a call is on. It reads
 * [AudioManager.getMode], which needs no permission. Only [AudioManager.MODE_NORMAL] allows playback; every other mode,
 * known or not, and an unreadable mode, is refused.
 */
interface CallAudioGate {
    /** The current mode, or [UNREADABLE]. */
    fun mode(): Int

    fun isAllowed(): Boolean = allows(mode())

    /** Whether a mode change is announced (API 31+). Without it the line "waits for the call" is cleared by a re-check. */
    val canListen: Boolean get() = false

    /** Calls [onChange] with every new mode (main thread). The returned handle stops it. */
    fun listen(onChange: (Int) -> Unit): AutoCloseable = AutoCloseable { }

    companion object {
        const val UNREADABLE = -100

        fun allows(mode: Int): Boolean = mode == AudioManager.MODE_NORMAL

        /** A gate over [read]; a throwing read is [UNREADABLE], which is refused. */
        fun reading(read: () -> Int): CallAudioGate = object : CallAudioGate {
            override fun mode(): Int = try { read() } catch (e: Exception) { UNREADABLE }
        }
    }
}

class AndroidCallAudioGate(context: Context) : CallAudioGate {
    private val appContext = context.applicationContext
    private val audio get() = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun mode(): Int = try { audio.mode } catch (e: Exception) { CallAudioGate.UNREADABLE }

    override val canListen: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    override fun listen(onChange: (Int) -> Unit): AutoCloseable {
        if (!canListen) return AutoCloseable { }
        val manager = audio
        val listener = AudioManager.OnModeChangedListener { mode -> onChange(mode) }
        manager.addOnModeChangedListener(ContextCompat.getMainExecutor(appContext), listener)
        return AutoCloseable { runCatching { manager.removeOnModeChangedListener(listener) } }
    }
}
