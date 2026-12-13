/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.StreamClock

/** What the stream's reader gets back from the composite, in order: composed stereo PCM, or a change that applies from the next byte of it. */
internal sealed class DrivenPart {
    class Pcm(val bytes: ByteArray) : DrivenPart()
    class Swap(val far: FarSrc, val gapFrames: Long, val carryHeard: Boolean) : DrivenPart()
    class Gap(val frames: Long) : DrivenPart()

    /** [frames] frames of call time that are not in the stream at this point: GAP windows only, no bytes (BabApps #569 r7, design D3). */
    class Splice(val frames: Long) : DrivenPart()
}

/**
 * Feeds a [CallComposite] from the reads of VOICE_CALL's record and turns what leaves it back into bytes (design W5-G02-D3 §4.2), for BOTH hosts of the
 * composite: [TakeoverFeed] (after K1) and [DirectAudioRecorderSession]. It owns the one clock of the composite's VOICE_CALL side: each chunk is placed by the record's
 * refreshed `getTimestamp` in BOOTTIME ([StreamClock], the fallback is the read moment), so a clock that runs fast or slow cannot make the offset against the sink grow.
 *
 * Reader thread only (not thread-safe). A chunk need not hold whole slots: the remainder waits for the next read.
 */
internal class CompositeDriver(
    private val composite: CallComposite,
    private val rate: Int,
    private val nowNanos: () -> Long = android.os.SystemClock::elapsedRealtimeNanos,
) {
    private val clock = StreamClock(rate)
    private val slotBytes = composite.slotFrames * 4
    private val carry = ByteArray(slotBytes)
    private var carryLen = 0
    private var framesIn = 0L
    private var framesOut = 0L
    private var untrusted = 0

    /** Splice markers not yet out: (the stream frame they belong at, their frames), oldest first. */
    private val markers = ArrayDeque<LongArray>()

    /** How many chunks were placed by the read moment because `getTimestamp` failed (the pairing is then flagged GAP_UNTRUSTED once per stream). */
    val untrustedChunks: Int get() = untrusted

    /** The moment a read that returns now would be stamped with: the reader keeps it with a chunk it holds back (BabApps #569 r4, composite RESUME). */
    fun readMoment(): Long = nowNanos()

    /** The record's `getTimestamp(BOOTTIME)`: (boottime nanos, frame position), or null when it failed. Called about once a second by the reader. */
    fun refreshClock(timestamp: Pair<Long, Long>?) { clock.refresh(timestamp); composite.driftPpm = clock.driftPpm }

    /** The measured drift of VOICE_CALL's clock against BOOTTIME, for the offset line. */
    val driftPpm: Double get() = clock.driftPpm

    /** [len] bytes of interleaved stereo PCM-16 just read (the read returned at [readNanos]). */
    fun push(buf: ByteArray, len: Int, readNanos: Long = nowNanos()): List<DrivenPart> {
        val frames = len / 4
        val total = carryLen + frames * 4
        val firstFrame = framesIn - carryLen / 4
        val placed = clock.place(firstFrame, readNanos, frames + carryLen / 4)
        if (placed.untrusted) { untrusted++; composite.noteTimestampUnavailable() }
        val slots = total / slotBytes
        if (slots > 0) {
            val bytes = ByteArray(slots * slotBytes)
            System.arraycopy(carry, 0, bytes, 0, carryLen)
            System.arraycopy(buf, 0, bytes, carryLen, bytes.size - carryLen)
            val used = bytes.size - carryLen
            val rest = frames * 4 - used
            System.arraycopy(buf, used, carry, 0, rest); carryLen = rest
            composite.pushVc(placed.nanos / 1_000_000L, toShorts(bytes))
        } else {
            System.arraycopy(buf, 0, carry, carryLen, frames * 4); carryLen += frames * 4
        }
        framesIn += frames
        return take(composite.drain())
    }

    /**
     * [frames] frames were lost at the current position of the capture (a ring overrun measured by the reader, or a stretch while the record was dead).
     * Returns what the composite has drained by now: the span itself leaves as a [DrivenPart.Gap], after the composite's delay.
     */
    fun gap(frames: Long, readNanos: Long = nowNanos()): List<DrivenPart> {
        composite.pushGap(clock.place(framesIn, readNanos, 0).nanos / 1_000_000L, frames)
        framesIn += frames
        return take(composite.drain())
    }

    /** What [endRecord] left: the slot it pushed, and how many frames of it were padding (not read from the record). */
    class EndOfRecord(val parts: List<DrivenPart>, val padFrames: Long)

    /**
     * The record died (BabApps #569). The partial slot [carry] is padded with zeros to a whole slot and pushed NOW, before any gap, so the slots
     * stay whole and a gap never lands inside one. The padded frames are returned: the reader subtracts them from the dead span, so the frame
     * total stays exact.
     */
    fun endRecord(readNanos: Long = nowNanos()): EndOfRecord {
        if (carryLen == 0) return EndOfRecord(take(composite.drain()), 0L)
        val frames = carryLen / 4
        val placed = clock.place(framesIn - frames, readNanos, frames)
        if (placed.untrusted) { untrusted++; composite.noteTimestampUnavailable() }
        val padFrames = ((slotBytes - carryLen) / 4).toLong()
        val bytes = ByteArray(slotBytes)
        System.arraycopy(carry, 0, bytes, 0, carryLen)
        composite.pushVc(placed.nanos / 1_000_000L, toShorts(bytes))
        carryLen = 0
        framesIn += padFrames
        return EndOfRecord(take(composite.drain()), padFrames)
    }

    /** A new record starts (a reopen): its frame positions count from 0 again, so the clock's frame origin moves to where the stream is now. */
    fun newRecord() = resync(0L)

    /**
     * The same record goes on after a run that put a gap or a marker into the stream (design D5): its frame position [recordFrames] (the frames
     * read from it so far) now stands at the stream's current frame, so the clock's origin moves by what the run added.
     */
    fun resync(recordFrames: Long) { clock.rebase(framesIn - recordFrames) }

    /**
     * [frames] frames of call time are missing from the stream at its current position (design D3). The marker waits here until the composite's
     * output has reached this stream frame (it lags by the composite's delay), so its GAP windows land where the time was lost; [finish] lets out
     * the rest. Returns what the composite has drained by now.
     */
    fun splice(frames: Long): List<DrivenPart> {
        if (frames > 0L) markers.addLast(longArrayOf(framesIn, frames))
        return take(composite.drain())
    }

    /** The end: the sink's last player read has been taken (bounded); everything still held leaves, unverified far slots as zeros, then every marker. */
    fun finish(): List<DrivenPart> {
        val parts = ArrayList(take(composite.finish()))
        while (markers.isNotEmpty()) parts += DrivenPart.Splice(markers.removeFirst()[1])
        return parts
    }

    private fun take(outs: List<CompositeOut>): List<DrivenPart> {
        if (outs.isEmpty() && markers.isEmpty()) return emptyList()
        val parts = ArrayList<DrivenPart>()
        var pending = java.io.ByteArrayOutputStream()
        fun flush() { if (pending.size() > 0) { parts += DrivenPart.Pcm(pending.toByteArray()); framesOut += pending.size() / 4L; pending = java.io.ByteArrayOutputStream() } }
        fun dueMarkers() { while (markers.isNotEmpty() && markers.first()[0] <= framesOut + pending.size() / 4L) { flush(); parts += DrivenPart.Splice(markers.removeFirst()[1]) } }
        for (o in outs) {
            dueMarkers()
            when (o) {
                is CompositeOut.Pcm -> { val b = toBytes(o.stereo); pending.write(b, 0, b.size) }
                is CompositeOut.Swap -> { flush(); parts += DrivenPart.Swap(o.far, o.gapFrames, o.carryHeard) }
                is CompositeOut.Gap -> { flush(); parts += DrivenPart.Gap(o.frames); framesOut += o.frames }
            }
        }
        dueMarkers()
        flush()
        return parts
    }

    private fun toShorts(b: ByteArray): ShortArray {
        val s = ShortArray(b.size / 2)
        for (i in s.indices) s[i] = ((b[2 * i].toInt() and 0xFF) or (b[2 * i + 1].toInt() shl 8)).toShort()
        return s
    }

    private fun toBytes(s: ShortArray): ByteArray {
        val b = ByteArray(s.size * 2)
        for (i in s.indices) { b[2 * i] = s[i].toByte(); b[2 * i + 1] = (s[i].toInt() shr 8).toByte() }
        return b
    }
}
