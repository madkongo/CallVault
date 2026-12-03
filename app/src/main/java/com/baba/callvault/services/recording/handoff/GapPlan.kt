/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording.handoff

/**
 * Where a gap lands inside the encoder's input (G02-D2, design §3.4, r5 L3): the first gap, which starts at "the next frame read after
 * its zeros were written", and mid-stream gaps, which start at an exact frame of the STREAM's output (the frames the relay wrote after the
 * first gap). The stream's origin in the encoder's input is known once the first gap has been handed out (start + frames), so a mid-stream
 * request is stored relative and turned absolute then. Pure; the request side takes a lock because the relay thread asks and the encoder
 * thread splits. The encoder asks, per read, how its frames divide into normal and gap frames.
 */
class GapPlan {
    class Segment(val gap: Boolean, val frames: Int)
    class Span(val startFrame: Long, val frames: Long)

    private val lock = Any()
    private var nextFrames = 0L
    private val relative = ArrayDeque<Span>() // start = frames of stream output before the gap
    private val absolute = ArrayDeque<Span>()
    private var active: Span? = null
    private var activeIsFirst = false
    private var streamOrigin = -1L
    private var originAtNext = false

    /** Gaps that were fully handed out, in order, for the result. */
    val done = ArrayList<Span>()

    /** The first gap: it starts at the first frame of the next read that returns data. Requested BEFORE its zeros are written. */
    fun markNext(frames: Long) {
        synchronized(lock) {
            if (frames > 0) nextFrames += frames
            else if (streamOrigin < 0L) originAtNext = true // a first gap of 0 frames still says where the stream begins (r2 L1)
        }
    }

    /** A mid-stream gap that starts after [streamOutFrame] frames of the stream's output (the relay's own count). */
    fun markAtStream(streamOutFrame: Long, frames: Long) { if (frames > 0) synchronized(lock) { relative.addLast(Span(streamOutFrame, frames)) } }

    /** A gap that starts at exact absolute input frame [startFrame]. */
    fun markAt(startFrame: Long, frames: Long) { if (frames > 0) synchronized(lock) { absolute.addLast(Span(startFrame, frames)) } }

    /**
     * Splits a read of [frames] frames that begins at input frame [readStart]; call once per read, AFTER the read returned (so a first-gap
     * request made while the read was blocked applies to this read). A gap that began in an earlier read and has frames left continues.
     */
    fun split(readStart: Long, frames: Int): List<Segment> {
        val out = ArrayList<Segment>()
        var at = readStart
        var left = frames
        synchronized(lock) {
            while (left > 0) {
                if (active == null) startNext(at, left)
                val gap = active
                if (gap == null) { out += Segment(false, left); break }
                if (gap.startFrame > at) {
                    val n = minOf(gap.startFrame - at, left.toLong()).toInt()
                    out += Segment(false, n); at += n; left -= n
                    if (left == 0) break
                }
                val end = gap.startFrame + gap.frames
                val inGap = minOf(end - at, left.toLong()).toInt()
                out += Segment(true, inGap); at += inGap; left -= inGap
                if (at >= end) {
                    done += gap
                    if (activeIsFirst) streamOrigin = end
                    active = null
                }
            }
        }
        return out
    }

    /** Picks the next gap that starts within the frames [at, at + left). Under [lock]. */
    private fun startNext(at: Long, left: Int) {
        if (originAtNext && nextFrames == 0L) { originAtNext = false; if (streamOrigin < 0L) streamOrigin = at }
        if (nextFrames > 0L) {
            active = Span(at, nextFrames); activeIsFirst = true; nextFrames = 0L
            return
        }
        if (streamOrigin >= 0L) {
            while (relative.isNotEmpty()) absolute.addLast(relative.removeFirst().let { Span(streamOrigin + it.startFrame, it.frames) })
        }
        val a = absolute.firstOrNull()
        if (a != null && a.startFrame < at + left) {
            absolute.removeFirst()
            active = Span(maxOf(a.startFrame, at), a.frames - (maxOf(a.startFrame, at) - a.startFrame).coerceAtLeast(0L))
            activeIsFirst = false
        }
    }
}
