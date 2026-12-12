/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.baba.callvault.utils.AppLogger
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Writes scrcpy audio packets into an OGG (Opus) or MPEG-4/M4A (AAC) container via [MediaMuxer].
 *
 * You MUST call [close]: [MediaMuxer.stop] writes the container index (MP4 "moov" atom /
 * OGG final page flush). Without it the file may be unplayable by some audio players.
 *
 * Packet flow:
 *   CONFIG packet -> addAudioTrack() (one-time muxer setup with CSD)
 *   Audio packet  -> writeSampleData() with wall-clock PTS
 *
 * Timestamp strategy (BabApps #432, N2-057, corrected): the stream's own PTS made monotonic ([ScrcpyTimeline]), minus only
 * the time the user paused (the engine's total; the recorder's path has no pause). It used to be the arrival clock with
 * every gap over 400 ms squashed, which this comment then described as "real silences produce real gaps": they did not.
 * A stream whose PTS does not advance falls back to the arrival clock for that packet.
 * See https://github.com/Genymobile/scrcpy/pull/5870 for background.
 *
 * Maintainer's guide — when updating scrcpy-server, check the server files below to see if
 * CSD formats or MIME types have changed:
 *   https://github.com/Genymobile/scrcpy/blob/master/server/src/main/java/com/genymobile/scrcpy/device/Streamer.java
 *   https://github.com/Genymobile/scrcpy/blob/master/server/src/main/java/com/genymobile/scrcpy/audio/AudioCodec.java
 *
 * @param outputFileDescriptor Writable [java.io.FileDescriptor] for the output file (from SAF).
 * @param outputDisplayPath    Human-readable path for logs (e.g. "Recordings/call_….ogg").
 */
class ScrcpyAudioMuxer(
    private val outputFileDescriptor: java.io.FileDescriptor,
    private val outputDisplayPath: String,
    /** The engine's running total of paused time, in ns; the only time taken out of the timeline (N2-057). */
    pausedNanos: () -> Long = { 0L },
    /** The AAC sample journal (G02-E §2b): records only samples the muxer accepted, after the write. Closed with the muxer. */
    private val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
) : Closeable {

    /** Packet time → file time (BabApps #432, N2-057): the stream's own PTS minus the user's pauses, never an arrival gap. */
    private val timeline = ScrcpyTimeline(pausedNanos)

    /**
     * Whether [close] wrote the trailer: true when the muxer's stop returned, false when it threw or the muxer never started
     * (nothing written), null before [close]. The finish line and the engine's finish state read it (BabApps #432).
     */
    @Volatile var stopOk: Boolean? = null
        private set

    /** The dropped-frame warning is said once per muxer, not per packet (round 3). */
    private var notReadyLogged = false

    companion object {
        private const val TAG = "CV:ScrcpyAudioMuxer"
    }

    // Muxer state

    /** The underlying [MediaMuxer] instance; null until [initialize] is called. */
    private var muxer: MediaMuxer? = null

    /**
     * The audio track index assigned by [MediaMuxer.addTrack].
     * -1 means the track has not been added yet (waiting for the config packet).
     */
    private var audioTrackIndex = -1

    /**
     * True after [MediaMuxer.start] has been called successfully.
     * Guards [writePacket] so we never write before the muxer is started.
     */
    private var isMuxerStarted = false

    /**
     * PTS of the most recently written sample.
     * Used to enforce the strictly-monotonic-PTS requirement of [MediaMuxer]:
     * if the wall clock returns the same nanosecond twice (unlikely but theoretically possible),
     * we advance the PTS by 1 µs so [MediaMuxer] never rejects a duplicate timestamp.
     */
    private var lastWrittenPtsUs: Long = -1L


    /**
     * Creates the [MediaMuxer] instance for the container format matching [codec].
     * Safe to call multiple times; subsequent calls after the first are ignored.
     *
     * @param codec The [ScrcpyAudioCodec] enum entry whose [ScrcpyAudioCodec.outputFormat]
     *              determines the output container format (OGG for Opus, MPEG-4 for AAC, etc.).
     */
    fun initialize(codec: ScrcpyAudioCodec) {
        if (muxer != null) return // Already initialised; ignore duplicate calls.

        AppLogger.d(TAG, "Initialising muxer: codec=${codec.cliKey} format=${codec.outputFormat} path='$outputDisplayPath'")
        muxer = MediaMuxer(outputFileDescriptor, codec.outputFormat)
    }

    /**
     * Processes a single audio packet received from [ScrcpyClient].
     *
     * Config packets (CSD) are used to set up the muxer track; regular frames are written
     * as audio samples with a wall-clock–derived PTS.  Packets arriving before the muxer
     * track is ready are silently dropped (this should not happen in normal operation because
     * scrcpy always sends the config packet first).
     *
     * @param packet  The decoded packet from [ScrcpyClient.AudioPacketListener.onAudioPacket].
     * @param codec   The active [ScrcpyAudioCodec], used to determine the MIME type for the track.
     */
    @Synchronized
    fun writePacket(packet: ScrcpyClient.AudioPacket, codec: ScrcpyAudioCodec) {
        if (packet.isConfigPacket) {
            // Config packet: set up the audio track if we haven't yet.
            if (audioTrackIndex < 0) {
                addAudioTrack(configData = packet.data, codec = codec)
            }
            // Config packets carry no audio data; do not write them as samples.
            return
        }

        // Guard: only write if the muxer is fully started and we have a valid track.
        if (!isMuxerStarted || audioTrackIndex < 0) {
            if (!notReadyLogged) { notReadyLogged = true; AppLogger.w(TAG, "writePacket(): muxer not ready or closed; dropping frames (said once)") }
            return
        }

        // The stream's own PTS made monotonic, minus only the user's paused time (BabApps #432, N2-057). The old arrival-clock
        // PTS squashed every gap over 400 ms to 25 ms, which shortened the file and put a burst after a stall 1 µs apart.
        val normalizedPtsUs = timeline.ptsUs(packet.pts, System.nanoTime())

        val bufferInfo = MediaCodec.BufferInfo().apply {
            offset             = 0
            size               = packet.data.size
            presentationTimeUs = normalizedPtsUs
        }
        lastWrittenPtsUs = normalizedPtsUs

        // ByteBuffer.wrap() creates a view over the existing array with no copy.
        val m = muxer ?: return
        journal.beforeSample()
        m.writeSampleData(audioTrackIndex, ByteBuffer.wrap(packet.data), bufferInfo)
        journal.afterSample(packet.data.size, normalizedPtsUs) // only after the muxer accepted it
    }

    /**
     * Finalises the output file and releases the muxer.
     *
     * IMPORTANT: [MediaMuxer.stop] writes the container index (moov/EBML).  Without this call
     * the output file is structurally incomplete and some media players will refuse to open it.
     * [close] must therefore be called even if only a single audio frame was written.
     */
    @Synchronized
    override fun close() {
        if (isMuxerStarted) {
            AppLogger.d(TAG, "Finalising muxer for '$outputDisplayPath'")
            stopOk = runCatching { muxer?.stop() }.onFailure { e ->
                AppLogger.e(TAG, "Muxer stop failed (file may be incomplete): ${e.message}")
            }.isSuccess
        } else if (stopOk == null) {
            stopOk = false // nothing was ever written: not a finished file
        }
        runCatching { muxer?.release() }
        journal.close()
        muxer                  = null
        isMuxerStarted         = false
        audioTrackIndex        = -1
        lastWrittenPtsUs       = -1L
        AppLogger.d(TAG, "Muxer closed")
    }

    // Private helpers

    /**
     * Configures the muxer's audio track using the codec-specific data from the config packet,
     * then calls [MediaMuxer.start] to begin accepting sample data.
     *
     * @param configData  Raw CSD bytes from the scrcpy config packet (may be empty for Opus).
     * @param codec       The [ScrcpyAudioCodec] used to select the MIME type.
     */
    private fun addAudioTrack(configData: ByteArray, codec: ScrcpyAudioCodec) {
        val csdBytes = configData.takeIf { it.isNotEmpty() }
        if (csdBytes == null) {
            AppLogger.e(TAG, "Empty config data received. Cannot initialize audio track.")
            return
        }

        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, codec.mimeType)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, ScrcpyConfig.AUDIO_SAMPLE_RATE)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, ScrcpyConfig.AUDIO_CHANNELS)
            // "csd-0" is the standard key for codec-specific data buffer 0.
            setByteBuffer("csd-0", ByteBuffer.wrap(csdBytes))
        }

        audioTrackIndex = muxer?.addTrack(mediaFormat) ?: -1
        if (audioTrackIndex < 0) {
            AppLogger.e(TAG, "Failed to add audio track (addTrack returned $audioTrackIndex)")
            return
        }

        muxer?.start()
        isMuxerStarted = audioTrackIndex >= 0
        if (isMuxerStarted && codec.mimeType == MediaFormat.MIMETYPE_AUDIO_AAC) {
            val rate = ScrcpyConfig.AUDIO_SAMPLE_RATE
            journal.format(rate, ScrcpyConfig.AUDIO_CHANNELS, csdBytes, (1024L * 1_000_000L / rate).toInt())
        }
        AppLogger.d(TAG, "Audio track added (index=$audioTrackIndex mime=${codec.mimeType}) – muxer started")
    }
}
