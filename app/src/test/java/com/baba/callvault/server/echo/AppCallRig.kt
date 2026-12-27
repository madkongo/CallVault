/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.server.encoder.EncoderIo
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.OutputEvent
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * The app-call capture loop's own pieces in the loop's own order (align, mix, feed, keep a copy), over a fake codec: what
 * VoipCaptureSession does for every 20 ms once both sides are paired. Synthetic sound only.
 */
internal class AppCallRig(
    aligner: EchoAligner = EchoAligner { it.run() },
    roomBytes: Long = Long.MAX_VALUE,
    newBlock: (Int) -> ByteArray = ::ByteArray,
) {
    class FakeIo : EncoderIo {
        var isTaking = true
        var queued = 0
        private var nowMs = 0L
        private var pending = 0
        private var isEosQueued = false
        private var isFormatSent = false
        fun now() = nowMs
        override fun dequeueInput(timeoutUs: Long): Int = if (isTaking) 0 else { nowMs += timeoutUs / 1000; -1 }
        override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) { queued++; pending++ }
        override fun queueEos(index: Int) { isEosQueued = true }
        override fun dequeueOutput(timeoutUs: Long): OutputEvent = when {
            !isFormatSent -> { isFormatSent = true; OutputEvent.FormatChanged }
            pending > 0 -> { pending--; OutputEvent.Buffer(1, size = 100, config = false, eos = false) }
            isEosQueued -> OutputEvent.Buffer(2, size = 0, config = false, eos = true)
            else -> { nowMs += timeoutUs / 1000; OutputEvent.TryAgain }
        }
        override fun startMuxer() = Unit
        override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) = Unit
        override fun stopCodec() = Unit
        override fun releaseCodec() = Unit
        override fun stopMuxer() = Unit
        override fun releaseMuxer() = Unit
    }

    val io = FakeIo()
    val pump = EncoderPump(io, now = io::now)
    val farAligner = SafeFarAligner(CHUNK * 2, aligner) {}
    val window = OpeningWindow(roomBytes, newBlock)
    var isPaused = false

    /** What the recording holds, left near and right far, and where its far side first moved (-1 = never). */
    val live = ByteArrayOutputStream()
    var changedAtFrame = -1

    fun play(near: ShortArray, far: ShortArray, fromFrame: Int = 0, toFrame: Int = far.size) {
        for (at in fromFrame..toFrame - CHUNK step CHUNK) chunk(bytes(near, at), bytes(far, at))
    }

    private fun chunk(near: ByteArray, far: ByteArray) {
        if (isPaused) return
        val mixed = farAligner.align(near, far)
        val stereo = stereo(near, mixed)
        val fed = pump.feed(stereo, stereo.size, 0L)
        window.fed(fed, near, mixed, farAligner.liveDelayFrames)
        if (fed != EncoderPump.Feed.QUEUED && fed != EncoderPump.Feed.RECOVERED) return
        if (changedAtFrame < 0 && farAligner.liveDelayFrames > 0) changedAtFrame = live.size() / 4
        live.write(stereo)
    }

    fun end(): OpeningWindow.End = window.end(960, farAligner::settledAtEnd)

    companion object {
        const val CHUNK = 960
        const val RATE = 48_000

        /** 270 ms, the report's delay, on the search's own 16 kHz grid. */
        const val LATE = 12_960

        fun stereo(near: ByteArray, far: ByteArray): ByteArray = ByteArray(near.size * 2) { i ->
            val at = i / 4 * 2 + i % 2
            if (i % 4 < 2) near[at] else far[at]
        }

        fun bytes(s: ShortArray, from: Int, frames: Int = CHUNK): ByteArray =
            ByteArray(frames * 2) { (s[from + it / 2].toInt() shr (8 * (it % 2))).toByte() }

        fun shorts(b: ByteArray): ShortArray =
            ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toShort() }

        /** The other person: noise as loud as speech, 1.5 s on and 0.5 s off, or without a pause. */
        fun farVoice(seconds: Int, isPausing: Boolean = true, seed: Int = 1): ShortArray {
            val rnd = Random(seed)
            return ShortArray(seconds * RATE) { i ->
                if (!isPausing || i % 96_000 < 72_000) (rnd.nextDouble(-1.0, 1.0) * 6_000).toInt().toShort() else 0
            }
        }

        /** The mic: the user, quietly, and the other person again [lateFrames] later. */
        fun micWithLateCopy(far: ShortArray, lateFrames: Int = LATE, ownPeak: Int = 300, seed: Int = 2): ShortArray =
            micWithMovingCopy(far, ownPeak, seed) { lateFrames }

        /** The same with a copy that is [lateAt] frames late at each frame of the mic. */
        fun micWithMovingCopy(far: ShortArray, ownPeak: Int = 300, seed: Int = 2, lateAt: (Int) -> Int): ShortArray {
            val rnd = Random(seed)
            return ShortArray(far.size) { i ->
                val from = i - lateAt(i)
                val copy = if (from >= 0) far[from].toInt() else 0
                (copy + rnd.nextDouble(-1.0, 1.0) * ownPeak).toInt().toShort()
            }
        }

        /** What the window keeps of a call whose line-up began to delay the far side by [delay] at frame [changeAt]. */
        fun window(near: ShortArray, far: ShortArray, changeAt: Int, delay: Int, newBlock: (Int) -> ByteArray = ::ByteArray): OpeningWindow {
            val mixed = ShortArray(far.size) { i -> if (i < changeAt) far[i] else far[i - delay] }
            val window = OpeningWindow(Long.MAX_VALUE, newBlock)
            for (at in 0..far.size - CHUNK step CHUNK) {
                window.fed(EncoderPump.Feed.QUEUED, bytes(near, at), bytes(mixed, at), if (at < changeAt) 0 else delay)
            }
            return window
        }

        fun opening(end: OpeningWindow.End): Opening = (end as OpeningWindow.End.Ready).opening

        fun delays(opening: Opening): OpeningDelays = OpeningDelays.of(opening) { 0L }

        fun pcm(opening: Opening, channels: Int): ByteArray =
            ByteArrayOutputStream().also { opening.writePcm(channels, it, delays(opening)) }.toByteArray()
    }
}
