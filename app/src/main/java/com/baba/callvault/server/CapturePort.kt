/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.media.AudioFormat
import android.media.AudioRecord
import com.baba.callvault.utils.AppLogger

/**
 * What the direct capture's reader needs from one `AudioRecord`, so the loop that drains it can be driven by a script in a
 * JVM test (BabApps #569/#571). The real implementation is [AudioRecordPort]; nothing here changes how the record is used.
 */
internal interface CapturePort {
    /** One blocking read of at most [len] bytes into [buf]; the `AudioRecord.read` result (bytes, 0, or a negative error code). */
    fun read(buf: ByteArray, len: Int): Int

    /** The record's ring size in frames; 0 when it cannot say. */
    val bufferSizeInFrames: Int

    /** `getTimestamp(BOOTTIME)` as (boottime nanos, frame position), or null when it failed. */
    fun timestamp(): Pair<Long, Long>?

    /** Registers [listener] for routing changes; returns the way to unregister, or null when registration failed (which changes nothing about the capture). */
    fun onRoutingChanged(listener: () -> Unit): (() -> Unit)?

    /** True while the record says it is recording. */
    val isRecording: Boolean

    /** `stop()` then `release()`; returns what `release()` threw, if anything. Never throws. */
    fun stopAndRelease(): Throwable?
}

/** A record that is open and installed in the session's slot, with the id the audit ledger gave it and its channel count. */
internal class Held(val port: CapturePort, val auditId: Int, val channels: Int)

/** A record just opened (not started, not yet installed). */
internal class OpenedDirect(val port: CapturePort, val channels: Int)

/** Opens and starts records for the direct capture: the first one and every reopen use the same code. */
internal interface CaptureOpener {
    /** Opens a record, [firstChannels] first and the other count second; null when none would initialise. May throw. */
    fun open(firstChannels: Int): OpenedDirect?

    /** Starts [port]'s record. Throws when it cannot. */
    fun start(port: CapturePort)
}

/** The reader's clock and its parking spot: the stop latch is the only thing a park waits on. */
internal interface ReaderTime {
    /** A monotonic clock in ms. */
    fun nowMs(): Long

    /** Waits up to [ms]; true when stop (or the start of a stop) released the wait early. */
    fun park(ms: Long): Boolean
}

internal class AudioRecordPort(val record: AudioRecord) : CapturePort {
    override fun read(buf: ByteArray, len: Int): Int = record.read(buf, 0, len)

    override val bufferSizeInFrames: Int get() = runCatching { record.bufferSizeInFrames }.getOrDefault(0)

    override fun timestamp(): Pair<Long, Long>? {
        val ts = android.media.AudioTimestamp()
        return if (record.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) ts.nanoTime to ts.framePosition else null
    }

    override fun onRoutingChanged(listener: () -> Unit): (() -> Unit)? {
        val l = android.media.AudioRouting.OnRoutingChangedListener { listener() }
        val added = runCatching { record.addOnRoutingChangedListener(l, null) }
            .onFailure { AppLogger.d("CV:DirectCapture", "routing listener not registered: ${it.javaClass.simpleName}") }.isSuccess
        return if (added) ({ runCatching { record.removeOnRoutingChangedListener(l) }; Unit }) else null
    }

    override val isRecording: Boolean get() = record.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override fun stopAndRelease(): Throwable? {
        runCatching { record.stop() }
        return runCatching { record.release() }.exceptionOrNull()
    }

}

/** The real opener: the host's one `AudioRecord` opener (vivo and Honor recovery included); stereo first for the first record. */
internal class DirectCaptureOpener(private val androidSource: Int, private val sampleRate: Int, private val startWhat: String) : CaptureOpener {
    override fun open(firstChannels: Int): OpenedDirect? {
        val masks = if (firstChannels == 1) intArrayOf(AudioFormat.CHANNEL_IN_MONO, AudioFormat.CHANNEL_IN_STEREO)
        else intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)
        for (channelMask in masks) {
            val channels = if (channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            // shell uid holds CAPTURE_AUDIO_OUTPUT; the daemon is not an app. Opened through the host's one opener,
            // which survives vivo's modified constructor (otherwise every vivo phone call fell back to scrcpy).
            val rec = HostAudioRecord.open(
                "direct capture (source=$androidSource, ch=$channels)", androidSource, sampleRate, channelMask,
                AudioFormat.ENCODING_PCM_16BIT, minBuf * BUFFER_FACTOR,
            )
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return OpenedDirect(AudioRecordPort(rec), channels)
            runCatching { rec?.release() }
        }
        return null
    }

    override fun start(port: CapturePort) {
        HostAudioRecord.start(startWhat, (port as AudioRecordPort).record)
    }

    private companion object { const val BUFFER_FACTOR = 4 }
}
