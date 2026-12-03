/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What the recorder's composite says about itself, for the tester's report (G02-D3, owner decision 2026-12-03: the V-checks are answered from the debug report). The
 * recorder has no always-on log of its own that the app reads, so it keeps these typed records and the app prints them at the call's end, as it does the takeover trace.
 * Closed words and small numbers only; never a uid, package or path. A ring: the oldest line goes first, and the periodic OFFSET line never pushes out a privacy line
 * (those are kept apart).
 */
internal class CompositeTrace(private val maxPeriodic: Int = MAX_PERIODIC, private val maxPinned: Int = MAX_PINNED) {
    enum class Event { OFFSET, SINK_CLOSED, SINK_PRIVACY, LEVELS, PLAYER_CLASS, TS_UNAVAILABLE, K2_SHIFT, GAP }

    private val periodic = ArrayDeque<String>()
    private val pinned = ArrayDeque<String>()

    /**
     * `c1;EVENT;code;a;b;c;d`: [code] is a closed word (an enum's name) or NONE. A [pinned] line (a privacy event, a start line, a change, a gap) is kept apart from the
     * periodic ones, so a long call's every-10-s lines never push out the line that says why a sink closed or where a gap was.
     */
    @Synchronized
    fun note(event: Event, code: String, a: Long = 0L, b: Long = 0L, c: Long = 0L, d: Long = 0L, pinned: Boolean = event != Event.OFFSET && event != Event.LEVELS) {
        val line = "$VERSION;${event.name};$code;$a;$b;$c;$d"
        val q = if (pinned) this.pinned else periodic
        val cap = if (pinned) maxPinned else maxPeriodic
        if (q.size >= cap) q.removeFirst()
        q.addLast(line)
    }

    @Synchronized fun dump(): String = (pinned + periodic).joinToString("\n")
    @Synchronized fun clear() { periodic.clear(); pinned.clear() }

    companion object {
        const val VERSION = "c1"
        const val DUMP_KEY = "composite_trace"
        const val MAX_PERIODIC = 60
        const val MAX_PINNED = 64
    }
}
