/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The per-channel runs of exact digital zeros that the app's trigger reads (G02-D3 design §2.1 "The runs published": `[all, any, near, farSelected,
 * farVoiceCall, farSink]`; this class owns the last four). A run is the number of ms of consecutive 100 ms windows whose peak is exactly 0, counted from the
 * stream's start (a far side that never sounded is a run too: that is the Wi-Fi-call case); a window with any sound makes it 0. A stream that has not
 * delivered a window yet reads [NONE], never 0 and never a guess.
 *
 * Fed from the composite's own threads (VOICE_CALL on the reader, the sink on its reader, the selected far on the reader); each of the four streams has its own
 * window state under one lock held for microseconds. [publish] receives the four values each time a window of any stream closes.
 */
internal class CompositeRuns(rate: Int, private val publish: (LongArray) -> Unit) {
    private class Stream(val windowFrames: Int) {
        var filled = 0; var peak = 0; var windows = 0L; var runMs = NONE
        fun add(s: Short): Boolean {
            val a = if (s < 0) -s.toInt() else s.toInt()
            if (a > peak) peak = a
            if (++filled < windowFrames) return false
            runMs = if (peak == 0) (if (runMs < 0) WINDOW_MS else runMs + WINDOW_MS) else 0L
            filled = 0; peak = 0; windows++
            return true
        }
    }

    private val lock = Any()
    private val windowFrames = (rate * WINDOW_MS / 1000).toInt()
    private val near = Stream(windowFrames)
    private val farSelected = Stream(windowFrames)
    private val farVc = Stream(windowFrames)
    private val farSink = Stream(windowFrames)

    /** One 20 ms stereo slot of VOICE_CALL as captured (before any selection): feeds the near and VOICE_CALL-far streams. */
    fun vc(stereo: ShortArray, nearCh: Int) = synchronized(lock) {
        var closed = false
        var i = 0
        while (i + 1 < stereo.size) {
            closed = near.add(stereo[i + nearCh]) or closed
            closed = farVc.add(stereo[i + 1 - nearCh]) or closed
            i += 2
        }
        if (closed) emit()
    }

    /** One slot of the sink's mono audio as the sink reader captured it. */
    fun sink(mono: ShortArray) = synchronized(lock) {
        var closed = false
        for (s in mono) closed = farSink.add(s) or closed
        if (closed) emit()
    }

    /** One composed output slot: the far channel that actually went into the file. */
    fun selected(stereo: ShortArray, nearCh: Int) = synchronized(lock) {
        var closed = false
        var i = 0
        while (i + 1 < stereo.size) { closed = farSelected.add(stereo[i + 1 - nearCh]) or closed; i += 2 }
        if (closed) emit()
    }

    /** The sink was opened: its stream starts afresh (no window yet), so a run of an earlier sink never reads as this one's. */
    fun sinkOpened() = synchronized(lock) { farSink.filled = 0; farSink.peak = 0; farSink.runMs = NONE }

    /** The sink was closed: its run is unknown from now on (not the last value, which would read as fresh while nothing is measured). */
    fun sinkClosed() = synchronized(lock) { farSink.runMs = NONE; emit() }

    /** `[near, farSelected, farVoiceCall, farSink]` in ms, [NONE] for a stream with no complete window yet. */
    fun snapshot(): LongArray = synchronized(lock) { longArrayOf(near.runMs, farSelected.runMs, farVc.runMs, farSink.runMs) }

    private fun emit() = publish(longArrayOf(near.runMs, farSelected.runMs, farVc.runMs, farSink.runMs))

    companion object {
        const val WINDOW_MS = 100L
        const val NONE = -1L
    }
}
