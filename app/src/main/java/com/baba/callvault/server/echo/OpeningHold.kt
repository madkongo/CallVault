/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import java.io.OutputStream

/**
 * The one finished [Opening] the recorder keeps for the app to fetch after an app call (BabApps #698, design D13): until it is
 * read, a later call's takes its place, or [KEEP_MS] pass after the call's stop. A new call neither waits for it nor clears it.
 *
 * [later] runs a block after a delay, in milliseconds, on a thread of its own choosing. [nowMs] times the measuring in [read].
 */
internal class OpeningHold(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }, private val later: (Long, () -> Unit) -> Unit) {

    private class Held(val captureId: Long, val opening: Opening, val channels: Int)

    private var held: Held? = null

    /** The newest capture that was stopped; ids only grow. */
    private var endedUpTo = 0L
    private var isDropToTell = false

    /**
     * Takes over what [window] holds at the end of capture [captureId], and gives back its `opening:` line for the capture's
     * diagnostics. Never throws: the file does not depend on it.
     */
    fun handOver(captureId: Long, window: OpeningWindow, settledDelay: () -> Int?, codec: ScrcpyAudioCodec, bitRate: Int, channels: Int): String {
        val line = try {
            when (val end = window.end(if (codec == ScrcpyAudioCodec.AAC) AAC_FRAME else OPUS_FRAME, settledDelay)) {
                OpeningWindow.End.None -> OpeningLine.NONE
                is OpeningWindow.End.Off -> OpeningLine.off(end.reason)
                is OpeningWindow.End.Late -> OpeningLine.late(captureId, millis(end.delayFrames.toLong()), millis(end.atFrames))
                is OpeningWindow.End.Ready -> {
                    keep(Held(captureId, end.opening, channels))
                    val ready = OpeningLine.Ready(captureId, end.opening.rule, millis(end.opening.delayFrames.toLong()), end.opening.swapFrames, codec, bitRate, channels)
                    OpeningLine.ready(ready)
                }
            }
        } catch (_: Throwable) {
            OpeningLine.off(OpeningLine.Off.END)
        }
        return listOf(takeDropNote(), line).filter { it.isNotEmpty() }.joinToString("\n")
    }

    /** Capture [captureId] was stopped: only now can the app ask. Its loop may have ended long before (a mic given up early), or end later. */
    fun callEnded(captureId: Long) = dropLater { endedUpTo = maxOf(endedUpTo, captureId) }

    private fun keep(now: Held) = dropLater { held = now }

    /** The stop and the hand-over come in either order; the later of the two starts the time. */
    private fun dropLater(change: () -> Unit) {
        val id = synchronized(this) {
            change()
            held?.captureId?.takeIf { it <= endedUpTo }
        } ?: return
        startTimer(id)
    }

    /** The timer holds the id and never the sound, which is 11.5 MB and often read long before. */
    private fun startTimer(id: Long) = later(KEEP_MS) { drop(id) }

    @Synchronized
    private fun drop(captureId: Long) {
        if (held?.captureId != captureId) return
        held = null
        isDropToTell = true
    }

    /** Said with the next call's line: the recorder has no always-on log of its own. */
    @Synchronized
    private fun takeDropNote(): String = if (isDropToTell) OpeningLine.DROPPED.also { isDropToTell = false } else ""

    @Synchronized
    private fun take(captureId: Long): Held? = held?.takeIf { it.captureId == captureId }?.also { held = null }

    /**
     * Finds the delays of capture [captureId]'s opening, writes it corrected to [out] and forgets it. The answer is an
     * [OpeningAnswer]. Never throws.
     */
    fun read(captureId: Long, out: OutputStream): String {
        val found = take(captureId) ?: return OpeningAnswer.GONE
        return try {
            val delays = OpeningDelays.of(found.opening, nowMs)
            val check = found.opening.writePcm(found.channels, out, delays)
            out.flush()
            OpeningAnswer.ok(found.opening.frames, check, delays.used)
        } catch (t: Throwable) {
            OpeningAnswer.failed(t)
        }
    }

    companion object {
        const val KEEP_MS = 60_000L
        private const val OPUS_FRAME = 960
        private const val AAC_FRAME = 1_024

        fun millis(frames: Long): Long = frames * 1_000 / EchoAligner.SAMPLE_RATE
    }
}

/**
 * What `readOpening` answers (design D8, D25): `v1;ok;frames=N;check=F;stretches=S;tried=R;heard=H;delays=K;minMs=A;maxMs=B` (F = -1
 * for no stretch to compare, the rest is [OpeningDelays.Used]), `v1;gone` or `v1;failed`.
 */
internal sealed interface OpeningAnswer {
    data class Ok(val frames: Int, val checkFrom: Int?, val used: OpeningDelays.Used) : OpeningAnswer
    object Gone : OpeningAnswer
    object Failed : OpeningAnswer

    companion object {
        const val GONE = "v1;gone"
        private const val FAILED = "v1;failed"
        private val OK = Regex("""v1;ok;frames=(\d{1,8});check=(-1|\d{1,8});stretches=(\d{1,4});tried=(\d{1,4});heard=(\d{1,4});delays=(\d{1,4});minMs=(\d{1,3});maxMs=(\d{1,3})""")

        fun ok(frames: Int, checkFrom: Int?, used: OpeningDelays.Used): String = "v1;ok;frames=$frames;check=${checkFrom ?: -1};" +
            "stretches=${used.stretches};tried=${used.tried};heard=${used.heard};delays=${used.delays};minMs=${used.minMs};maxMs=${used.maxMs}"

        fun failed(t: Throwable): String = "$FAILED;${t.javaClass.simpleName}"

        /** Anything that is not exactly one of ours counts as failed. */
        fun parse(text: String?): OpeningAnswer {
            if (text == GONE) return Gone
            val (frames, check, stretches, tried, heard, delays, minMs, maxMs) = OK.matchEntire(text.orEmpty())?.destructured ?: return Failed
            val used = OpeningDelays.Used(stretches.toInt(), tried.toInt(), heard.toInt(), delays.toInt(), minMs.toLong(), maxMs.toLong())
            return Ok(frames.toInt(), check.toInt().takeIf { it >= 0 }, used)
        }
    }
}
