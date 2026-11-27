/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import android.net.Uri
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.ChunkDecode
import com.baba.callvault.transcription.ChunkPlan
import java.io.File

/**
 * The recording as the cloud upload reads it: what it is, and each way of cutting it into requests. The one seam
 * between [CloudUploadRun]'s decisions and Android's media classes, so those decisions are tested on the JVM with the
 * real client and the real refusal mark.
 */
internal interface CloudAudio {
    val probe: CloudAudioSource.Probe
    val length: AudioDecoder.Length

    /** The whole file, for one request. */
    fun readAll(): ByteArray

    /** Seekable pass [index] of [plan], packets copied into [outputFormat]; null when there is no audio track. */
    fun remuxPass(plan: List<ChunkPlan.Chunk>, index: Int, outputFormat: Int): CloudAudioSource.Cut?

    /** Seekable pass [index] of [plan] decoded to 16 kHz mono: where it really starts, and its samples. */
    fun decodePass(plan: List<ChunkPlan.Chunk>, index: Int, stop: () -> Boolean): Pair<Long, FloatArray>

    /** The whole recording as container pieces, with no seek ([SequentialRemux]). */
    fun remuxSequential(outputFormat: Int, stop: () -> Boolean): SequentialRemux.Outcome

    /** The whole recording decoded once, front to back, in windows (C122). */
    fun decodeSequential(stop: () -> Boolean, onWindow: (AudioDecoder.DecodedWindow) -> Unit)
}

/** [CloudAudio] over a real recording. */
internal class UriCloudAudio(
    private val context: Context,
    private val uri: Uri,
    override val length: AudioDecoder.Length,
    override val probe: CloudAudioSource.Probe,
) : CloudAudio {

    override fun readAll(): ByteArray = CloudAudioSource.readAll(context, uri)

    override fun remuxPass(plan: List<ChunkPlan.Chunk>, index: Int, outputFormat: Int): CloudAudioSource.Cut? {
        val chunk = plan[index]
        val toMs = if (plan.size == 1 || chunk.endMs <= 0L) Long.MAX_VALUE else chunk.endMs
        return CloudAudioSource.remux(context, uri, chunk.decodeFromMs, toMs, outputFormat, context.cacheDir)
    }

    override fun decodePass(plan: List<ChunkPlan.Chunk>, index: Int, stop: () -> Boolean): Pair<Long, FloatArray> {
        val slice = ChunkDecode.decode(context, uri, plan, index, speakers = null, shouldStop = stop)
        return slice.startMs to slice.audio
    }

    override fun remuxSequential(outputFormat: Int, stop: () -> Boolean): SequentialRemux.Outcome {
        val dir = CloudAudioSource.newPiecesDir(context.cacheDir)
        val outcome = CloudAudioSource.remuxSequential(context, uri, outputFormat, dir, stop)
        // On a refusal or a stop no piece is left; the folder goes too. Pieces are deleted with it by the caller.
        if (outcome !is SequentialRemux.Outcome.Pieces || outcome.pieces.isEmpty()) dir.deleteRecursively()
        return outcome
    }

    override fun decodeSequential(stop: () -> Boolean, onWindow: (AudioDecoder.DecodedWindow) -> Unit) {
        AudioDecoder.decodeWindows(context, uri, shouldStop = stop, overlapMs = CloudSeam.CLOUD_OVERLAP_MS, onWindow = onWindow)
    }

    companion object {
        /** Deletes [pieces] and the folder they were written to. */
        fun deletePieces(pieces: List<SequentialRemux.Piece>) {
            pieces.forEach { it.file.delete() }
            pieces.mapNotNull { it.file.parentFile }.distinct().forEach(File::deleteRecursively)
        }
    }
}
