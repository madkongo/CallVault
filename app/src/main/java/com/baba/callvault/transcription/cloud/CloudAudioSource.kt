/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.nio.ByteBuffer
import com.baba.callvault.data.merge.SampleFlags

/**
 * Reads a recording for the cloud path without decoding it: what it is, its bytes, and a pass of it
 * remuxed — packets copied into a new container, never re-encoded (issue #48).
 */
object CloudAudioSource {

    /** What the cloud path needs to know before choosing how to send a recording. */
    data class Probe(
        val fileName: String?,
        val sizeBytes: Long,
        val trackMime: String?,
        /** 0 when unknown. Mono files give the speaker labeller nothing, so they are not decoded at all. */
        val channels: Int,
    )

    fun probe(context: Context, uri: Uri): Probe {
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        name = cursor.getString(0)
                        if (!cursor.isNull(1)) size = cursor.getLong(1)
                    }
                }
        }
        if (name == null) name = uri.lastPathSegment
        if (size < 0) {
            size = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }
                .getOrNull() ?: 0L
        }
        val (mime, channels) = runCatching { trackInfo(context, uri) }.getOrDefault(null to 0)
        return Probe(name, size.coerceAtLeast(0L), mime, channels)
    }

    private fun trackInfo(context: Context, uri: Uri): Pair<String?, Int> {
        val extractor = MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { extractor.setDataSource(it.fileDescriptor) }
            val format = audioTrack(extractor)?.let { extractor.getTrackFormat(it) } ?: return null to 0
            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
            return format.getString(MediaFormat.KEY_MIME) to channels
        } finally {
            extractor.release()
        }
    }

    /** The whole file. Only called under [UploadFormat.SINGLE_UPLOAD_MAX_BYTES]. */
    fun readAll(context: Context, uri: Uri): ByteArray =
        requireNotNull(context.contentResolver.openInputStream(uri)) { "Cannot open the recording" }.use { it.readBytes() }

    /** A remuxed pass: its bytes, and where its first packet really sits in the call. */
    data class Cut(val bytes: ByteArray, val startMs: Long) {
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = System.identityHashCode(this)
    }

    /**
     * The packets from [fromMs] (at the sync point at or before it) to [toMs], in [outputFormat]
     * (a `MediaMuxer.OutputFormat`). Returns null when the file has no audio track.
     */
    fun remux(context: Context, uri: Uri, fromMs: Long, toMs: Long, outputFormat: Int, cacheDir: File): Cut? {
        val extractor = MediaExtractor()
        val out = File.createTempFile("cloud-pass", ".bin", cacheDir)
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { extractor.setDataSource(it.fileDescriptor) }
            val track = audioTrack(extractor) ?: return null
            extractor.selectTrack(track)
            com.baba.callvault.transcription.SeekAtOrBefore.seek(
                com.baba.callvault.transcription.ExtractorTrack(extractor), fromMs * US_PER_MS,
            )
            val muxer = MediaMuxer(out.absolutePath, outputFormat)
            var firstUs = -1L
            try {
                val target = muxer.addTrack(extractor.getTrackFormat(track))
                muxer.start()
                val buffer = ByteBuffer.allocate(BUFFER_BYTES)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val size = extractor.readSampleData(buffer, 0)
                    val timeUs = extractor.sampleTime
                    if (size < 0 || timeUs < 0 || (toMs != Long.MAX_VALUE && timeUs > toMs * US_PER_MS)) break
                    if (firstUs < 0) firstUs = timeUs
                    // Times start at zero in the new file, so the service's timestamps are pass-relative.
                    info.set(0, size, timeUs - firstUs, SampleFlags.toBufferFlags(extractor.sampleFlags))
                    muxer.writeSampleData(target, buffer, info)
                    extractor.advance()
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
            if (firstUs < 0) return Cut(ByteArray(0), fromMs)
            return Cut(out.readBytes(), firstUs / US_PER_MS)
        } finally {
            extractor.release()
            out.delete()
        }
    }

    /**
     * The whole recording as container pieces, read once from the start with no seek (G10 §5.1): for a recording whose
     * length is not declared. See [SequentialRemux] for the cut. The pieces are written under [dir], which the caller
     * deletes with them; on a refusal or a stop nothing is left there.
     */
    internal fun remuxSequential(
        context: Context,
        uri: Uri,
        outputFormat: Int,
        dir: File,
        stop: () -> Boolean,
    ): SequentialRemux.Outcome {
        val extractor = MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { extractor.setDataSource(it.fileDescriptor) }
                ?: return SequentialRemux.Outcome.Refused("recording not opened")
            val track = audioTrack(extractor) ?: return SequentialRemux.Outcome.Refused("no audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val buffer = ByteBuffer.allocate(BUFFER_BYTES)
            val source = SequentialRemux.PacketSource {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                val timeUs = extractor.sampleTime
                if (size < 0 || timeUs < 0) return@PacketSource null
                val bytes = ByteArray(size)
                buffer.position(0)
                buffer.get(bytes, 0, size)
                val flags = SampleFlags.toBufferFlags(extractor.sampleFlags)
                extractor.advance()
                SequentialRemux.Packet(timeUs, bytes, flags)
            }
            return SequentialRemux.cut(source, { index -> MuxerPiece.open(File(dir, "piece-$index.bin"), format, outputFormat) }, stop)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e // an IllegalStateException too: never turned into a refusal and a WAV fallback
        } catch (e: java.io.IOException) {
            return SequentialRemux.Outcome.Refused(e.javaClass.simpleName)
        } catch (e: IllegalArgumentException) {
            return SequentialRemux.Outcome.Refused(e.javaClass.simpleName)
        } catch (e: IllegalStateException) {
            return SequentialRemux.Outcome.Refused(e.javaClass.simpleName)
        } finally {
            extractor.release()
        }
    }

    /** One piece written by a [MediaMuxer]. */
    private class MuxerPiece private constructor(
        private val file: File,
        private val muxer: MediaMuxer,
        private val track: Int,
    ) : SequentialRemux.PieceWriter {
        private val info = MediaCodec.BufferInfo()

        override fun write(packet: SequentialRemux.Packet, pieceTimeUs: Long) {
            info.set(0, packet.bytes.size, pieceTimeUs, packet.flags)
            muxer.writeSampleData(track, ByteBuffer.wrap(packet.bytes), info)
        }

        override fun finish(): File {
            try {
                muxer.stop()
            } finally {
                muxer.release()
            }
            return file
        }

        override fun abandon() {
            runCatching { muxer.release() }
            file.delete()
        }

        companion object {
            fun open(file: File, format: MediaFormat, outputFormat: Int): MuxerPiece {
                val muxer = MediaMuxer(file.absolutePath, outputFormat)
                var opened = false
                try {
                    val track = muxer.addTrack(format)
                    muxer.start()
                    opened = true
                    return MuxerPiece(file, muxer, track)
                } finally {
                    // A muxer that did not start is released here; a started one by finish() or abandon().
                    if (!opened) {
                        muxer.release()
                        file.delete()
                    }
                }
            }
        }
    }

    /**
     * A fresh folder for one run's pieces, under the app's cache. Folders a killed process left behind are removed
     * once they are [STALE_PIECES_MS] old (a running run's folder is never that old: a piece is sent within minutes).
     */
    fun newPiecesDir(cacheDir: File, nowMs: Long = System.currentTimeMillis()): File {
        val root = File(cacheDir, PIECES_DIR)
        root.listFiles()?.filter { nowMs - it.lastModified() > STALE_PIECES_MS }?.forEach { it.deleteRecursively() }
        return File(root, "run-$nowMs-${java.util.UUID.randomUUID()}").apply { mkdirs() }
    }

    private const val PIECES_DIR = "cloud-pieces"
    private const val STALE_PIECES_MS = 6L * 60 * 60 * 1000

    private fun audioTrack(extractor: MediaExtractor): Int? = (0 until extractor.trackCount).firstOrNull { i ->
        extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
    }

    private const val US_PER_MS = 1000L

    /** Comfortably above one Opus or AAC packet. */
    private const val BUFFER_BYTES = 256 * 1024
}
