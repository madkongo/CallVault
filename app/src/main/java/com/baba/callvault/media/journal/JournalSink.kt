/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.media.journal

import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * Where an encoder's writer tells the [AacJournal] what it handed the muxer (G02-E §2b, E8). One encoder thread calls it.
 *
 * The order is the design's, binding (brief correction 1): [beforeSample] (a clock stamp, at most once a second) just before
 * `writeSampleData`, and [afterSample] (the size record) only after that write returned. A write that threw gets no record, so the
 * journal can lag the mdat by one sample but never holds a phantom.
 *
 * **Never blocks or breaks the recording (L3):** every method returns normally. The first write that throws, or that takes longer than
 * [SLOW_WRITE_MS], marks the journal broken; it is closed and every later call is a no-op. [onBroken] gets one line, once.
 */
interface JournalSink {
    fun format(rate: Int, channels: Int, csd: ByteArray, frameUs: Int)
    fun beforeSample()
    fun afterSample(size: Int, ptsUs: Long)
    fun close()

    /** No journal (Opus, an old recorder, journal creation failed). */
    object None : JournalSink {
        override fun format(rate: Int, channels: Int, csd: ByteArray, frameUs: Int) = Unit
        override fun beforeSample() = Unit
        override fun afterSample(size: Int, ptsUs: Long) = Unit
        override fun close() = Unit
    }

    companion object {
        /** One journal write slower than this (a blocked fd) drops the journal for the rest of the call. */
        const val SLOW_WRITE_MS = 200L

        /** A clock stamp is written before a sample write once this much has passed since the last one. */
        const val STAMP_EVERY_MS = 1_000L
    }
}

/**
 * The real [JournalSink] over an unbuffered stream (a `FileOutputStream` on the journal fd: each write is one `write(2)` into the page
 * cache, which survives a process kill; no fsync, so a power loss falls to the parser path).
 */
class StreamJournalSink private constructor(
    private val out: OutputStream,
    private val clockMs: () -> Long,
    private val onBrokenLine: Said,
) : JournalSink {

    /** Where the "broken" line goes: typed, so a caller that wants text renders it itself. */
    private fun interface Said { fun said(line: SafeLine) }

    /** The String form, for the callers that have not moved yet: the line reads as it always did. */
    @LegacyAlwaysOnLine
    constructor(out: OutputStream, clockMs: () -> Long, onBroken: (String) -> Unit) :
        this(out, clockMs, Said { line -> onBroken(line.render()) })

    @Volatile var broken: Boolean = false
        private set

    /** True once the format block was written: from then on the journal belongs to the writer that wrote it. */
    val started: Boolean get() = formatWritten
    private var formatWritten = false
    private var lastStamp = Long.MIN_VALUE
    private var frameUs = 0L
    private var expectedPts = 0L
    private val rec = ByteBuffer.allocate(2 + 8 + 2).order(ByteOrder.LITTLE_ENDIAN)
    private val stamp = ByteBuffer.allocate(2 + 8).order(ByteOrder.LITTLE_ENDIAN)

    override fun format(rate: Int, channels: Int, csd: ByteArray, frameUs: Int) {
        if (broken || formatWritten) return
        this.frameUs = frameUs.toLong()
        if (write(AacJournal.formatBlock(rate, channels, csd, frameUs), Part.FORMAT)) formatWritten = true
    }

    override fun beforeSample() {
        if (broken || !formatWritten) return
        val now = clockMs()
        if (lastStamp != Long.MIN_VALUE && now - lastStamp < JournalSink.STAMP_EVERY_MS) return
        stamp.clear()
        stamp.putShort(AacJournal.ESC_CLOCK.toShort()).putLong(now)
        if (write(stamp.array(), Part.STAMP, 10)) lastStamp = now
    }

    override fun afterSample(size: Int, ptsUs: Long) {
        if (broken || !formatWritten) return
        if (size !in 1..AacJournal.MAX_SAMPLE) { breakWith(MiscLines.JRN_SAMPLE_SIZE); return }
        rec.clear()
        val off = kotlin.math.abs(ptsUs - expectedPts) > frameUs
        if (off) rec.putShort(AacJournal.ESC_PTS.toShort()).putLong(ptsUs)
        rec.putShort(size.toShort())
        // One write(2) for the pts escape and its sample, so a kill never splits them.
        if (write(rec.array(), Part.SAMPLE, rec.position())) expectedPts = ptsUs + frameUs
    }

    override fun close() {
        runCatching { out.close() }
    }

    private fun write(bytes: ByteArray, what: Part, length: Int = bytes.size): Boolean {
        val started = clockMs()
        val ok = runCatching { out.write(bytes, 0, length) }.isSuccess
        if (!ok) { breakWith(what.threw); return false }
        if (clockMs() - started > JournalSink.SLOW_WRITE_MS) { breakWith(what.slow); return true }
        return true
    }

    /** What a write was for, with the words its two failures say. */
    private enum class Part(val threw: MiscLines, val slow: MiscLines) {
        FORMAT(MiscLines.JRN_FORMAT_THREW, MiscLines.JRN_FORMAT_SLOW),
        STAMP(MiscLines.JRN_STAMP_THREW, MiscLines.JRN_STAMP_SLOW),
        SAMPLE(MiscLines.JRN_SAMPLE_THREW, MiscLines.JRN_SAMPLE_SLOW),
    }

    private fun breakWith(reason: MiscLines) {
        if (broken) return
        broken = true
        runCatching { out.close() }
        runCatching { onBrokenLine.said(SafeLine.of(MiscLines.JRN_BROKEN, Arg.line(SafeLine.of(reason)))) }
    }

    companion object {
        /** A sink whose "broken" line is typed. */
        fun typed(out: OutputStream, clockMs: () -> Long, onBroken: (SafeLine) -> Unit): StreamJournalSink = StreamJournalSink(out, clockMs, Said { onBroken(it) })
    }
}
