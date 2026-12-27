/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import android.content.Context
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.os.Process
import android.telephony.TelephonyManager
import com.baba.callvault.data.merge.MergeFormat
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.echo.Opening
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.server.encoder.EncoderOpener
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.MediaEncoderIo
import com.baba.callvault.services.recording.ScrcpyLevelDecode
import com.baba.callvault.services.recording.VoipTelephonyGate
import com.baba.callvault.services.recording.echostart.FrameSwap.readChunk
import com.baba.callvault.services.recording.echostart.OpeningFix.Piece
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** [OpeningFix.World] on the phone, with [recorder] as the recorder that made the recording. */
internal class OpeningFixPhone(private val context: Context, private val recorder: IRecorderService) : OpeningFix.World {

    override val folder: File = OpeningFix.folder(context)

    override fun freeBytes(): Long = context.cacheDir.usableSpace

    /**
     * Telecom's own answer decides. The telephony state is asked only when Telecom cannot be read, because an app call moves that
     * state too: OFFHOOK alone would switch the fix off on the phones that need it.
     */
    override fun isPhoneCallUp(): Boolean? = VoipTelephonyGate.managedCallOrNull(context)
        ?: runCatching { context.getSystemService(TelephonyManager::class.java)?.callState }.getOrNull()?.let { it != TelephonyManager.CALL_STATE_IDLE }

    /** Not flushed to disk here: a killed process does not need it, and no stop path waits for the disk. */
    override fun markComplete(staging: File): Boolean =
        runCatching { StagingNote.markOrphanStop(staging, OrphanStop.CALL_ENDED, appCall = true, durable = false) }.getOrDefault(false)

    /** Slightly below normal: the recording waits for this to be published, and the background group gets a small share of a busy phone. */
    override fun lowerThreadPriority() = Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE)

    /** Read-write and never append: some phones refuse the recorder an append-only descriptor (BabApps #561). */
    override fun readOpening(captureId: Long, pcm: File): String? {
        val mode = ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
        return ParcelFileDescriptor.open(pcm, mode).use { recorder.readOpening(captureId, it) }
    }

    override fun encode(pcm: File, like: OpeningLine.Ready, to: File, goOn: () -> Unit) {
        val codec = like.codec
        val encoder = EncoderOpener.open(codec.mimeType, RATE, like.channels, codec, like.bitRate, MAX_INPUT_BYTES) { AppLogger.w(TAG, it) }
        var pump: EncoderPump? = null
        try {
            val opened = EncoderPump(MediaEncoderIo(encoder, MediaMuxer(to.path, codec.outputFormat)))
            pump = opened
            encoder.start()
            FileInputStream(pcm).use { feedAll(it, opened, like.channels, goOn) }
        } finally {
            // The pump releases the encoder and the muxer; without one only the encoder was opened.
            val end = pump?.finish()
            if (end == null) runCatching { encoder.release() }
            else if (!end.confirmed) AppLogger.w(TAG, "The opening's encode did not finish: eos=${end.eosReached} mux=${end.muxStopOk}")
        }
    }

    /** 960 samples at a time, as the recorder feeds a call. An encode cut short has too few frames, which [FrameSwap] refuses. */
    private fun feedAll(input: FileInputStream, pump: EncoderPump, channels: Int, goOn: () -> Unit) {
        val chunk = ByteArray(Opening.CHUNK_FRAMES * 2 * channels)
        var frames = 0L
        while (input.readChunk(chunk) == chunk.size) {
            if (frames % RATE == 0L) goOn()
            val fed = pump.feed(chunk, chunk.size, frames * 1_000_000L / RATE)
            if (fed != EncoderPump.Feed.QUEUED && fed != EncoderPump.Feed.RECOVERED) throw IOException("the encoder took no input")
            frames += Opening.CHUNK_FRAMES
        }
    }

    override fun frameCount(file: File): Int = FileInputStream(file).use { MergeFormat.frameCount(it.fd) }

    override fun lengthMs(file: File): Long {
        val (extractor, format) = FileInputStream(file).use { MergeFormat.openAudio(it.fd) }
        extractor.release()
        return if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1_000 else 0L
    }

    override fun write(original: File, opening: File, swapFrames: Int, fixed: File, goOn: () -> Unit, onDoubt: (OggSwap.Doubt) -> Unit) =
        FrameSwap.write(original, opening, swapFrames, fixed, goOn, onDoubt)

    override fun check(original: File, fixed: File, swapFrames: Int, pcm: File, copy: FrameSwapRules.Copy, goOn: () -> Unit) =
        FrameSwap.check(original, fixed, swapFrames, pcm, copy, goOn)

    override fun decode(file: File, piece: Piece): ShortArray = ScrcpyLevelDecode.openFile(file, piece.skipFrames).use { source ->
        val out = ShortArray(piece.samples)
        val channels = source.channels
        var at = 0
        var got = 0
        var chunk = source.next()
        while (chunk != null && got < out.size) {
            for (frame in 0 until chunk.size / (2 * channels)) {
                if (at++ < piece.dropSamples || got == out.size) continue
                out[got++] = mono(chunk, frame, channels)
            }
            chunk = if (got < out.size) source.next() else null
        }
        out.copyOf(got)
    }

    private fun mono(pcm: ByteArray, frame: Int, channels: Int): Short =
        ((0 until channels).sumOf { sample(pcm, frame * channels + it) } / channels).toShort()

    private fun sample(pcm: ByteArray, index: Int): Int =
        ((pcm[2 * index].toInt() and 0xFF) or (pcm[2 * index + 1].toInt() shl 8)).toShort().toInt()

    private companion object {
        const val TAG = "CV:EchoStart"
        const val RATE = 48_000
        const val MAX_INPUT_BYTES = 16_384 // the recorder's own (VoipCaptureSession)
    }
}
