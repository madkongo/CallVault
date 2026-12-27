/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.echo.OpeningAnswer
import com.baba.callvault.server.echo.OpeningDelays
import com.baba.callvault.server.echo.OpeningLine
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** The phone and the recorder as [OpeningFix] sees them. Everything works unless a test replaces one step. */
internal class FakeFixWorld(override val folder: File) : OpeningFix.World {

    /** Every step in the order it ran, and the threads they ran on. */
    val steps = CopyOnWriteArrayList<String>()
    val threads = CopyOnWriteArrayList<Thread>()

    var free: () -> Long = { Long.MAX_VALUE }
    var phoneCall: () -> Boolean? = { false }
    var mark: (File) -> Boolean = { true }
    var read: (Long, File) -> String? = { _, pcm -> pcm.writeBytes(ByteArray(PCM_FRAMES * 2)); ok(checkFrom = 96_000) }
    var onEncode: (() -> Unit) -> Unit = { goOn -> repeat(PCM_FRAMES / 48_000) { goOn() } }
    var frames = 400
    var lengthMs: () -> Long = { 8_000L }
    var writeRefusal: FrameSwapRules.Refusal? = null
    var checkRefusal: FrameSwapRules.Refusal? = null
    var doubt: OggSwap.Doubt? = null
    val checkedAs = CopyOnWriteArrayList<FrameSwapRules.Copy>()
    var onWrite: (() -> Unit) -> Unit = {}
    var onCheck: (() -> Unit) -> Unit = {}
    var onDecode: (File) -> Unit = {}
    val pieces = CopyOnWriteArrayList<Pair<String, OpeningFix.Piece>>()

    /** The one sound both files hold, and by how many samples the second encode came out late (negative = early). */
    private val sound = Random(3).let { r -> ShortArray(PCM_FRAMES) { r.nextInt(-8_000, 8_000).toShort() } }
    var openingLate = 0
    var openingSound: ShortArray? = null

    private fun said(step: String) { steps += step; threads += Thread.currentThread() }

    override fun freeBytes(): Long = free()
    override fun isPhoneCallUp(): Boolean? { threads += Thread.currentThread(); return phoneCall() }
    override fun markComplete(staging: File): Boolean { said("mark"); return mark(staging) }
    override fun lowerThreadPriority() = Unit
    override fun readOpening(captureId: Long, pcm: File): String? { said("read $captureId"); return read(captureId, pcm) }
    override fun encode(pcm: File, like: OpeningLine.Ready, to: File, goOn: () -> Unit) { said("encode"); to.writeText("opening"); onEncode(goOn) }
    override fun frameCount(file: File): Int = frames
    override fun lengthMs(file: File): Long = lengthMs()
    override fun write(original: File, opening: File, swapFrames: Int, fixed: File, goOn: () -> Unit, onDoubt: (OggSwap.Doubt) -> Unit): FrameSwapRules.Written {
        said("write $swapFrames"); doubt?.let(onDoubt); onWrite(goOn); fixed.writeBytes(FIXED)
        return FrameSwapRules.Written(writeRefusal, if (doubt == null) FrameSwapRules.Copy.PAGES else FrameSwapRules.Copy.FRAMES)
    }
    override fun check(original: File, fixed: File, swapFrames: Int, pcm: File, copy: FrameSwapRules.Copy, goOn: () -> Unit): FrameSwapRules.Refusal? {
        said("check"); checkedAs += copy; onCheck(goOn); return checkRefusal
    }
    override fun decode(file: File, piece: OpeningFix.Piece): ShortArray {
        pieces += file.name to piece
        onDecode(file)
        val from = piece.skipFrames * 960 + piece.dropSamples
        val isOpening = file.name == "opening"
        if (isOpening) openingSound?.let { return it }
        val late = if (isOpening) openingLate else 0
        return ShortArray(piece.samples) { sound[from + it - late] }
    }

    companion object {
        const val PCM_FRAMES = 144_000
        val FIXED = "the corrected recording".toByteArray()

        fun ok(checkFrom: Int?) = OpeningAnswer.ok(PCM_FRAMES, checkFrom, OpeningDelays.Used(stretches = 6, tried = 5, heard = 4, delays = 2, minMs = 244, maxMs = 269))
        fun ready(rule: OpeningLine.Rule = OpeningLine.Rule.A, id: Long = 7) = OpeningLine.Ready(id, rule, 270, 215, ScrcpyAudioCodec.OPUS, 24_000, 1)
    }
}
