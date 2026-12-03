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
internal class CompositeTrace(private val maxPeriodic: Int = MAX_PERIODIC, private val maxPrivacy: Int = MAX_PRIVACY) {
    enum class Event { OFFSET, SINK_CLOSED, SINK_PRIVACY }

    private val periodic = ArrayDeque<String>()
    private val privacy = ArrayDeque<String>()

    /** `v1;EVENT;code;a;b;c;d`: [code] is a closed word (an enum's name) or NONE. */
    @Synchronized
    fun note(event: Event, code: String, a: Long = 0L, b: Long = 0L, c: Long = 0L, d: Long = 0L) {
        val line = "$VERSION;${event.name};$code;$a;$b;$c;$d"
        val q = if (event == Event.OFFSET) periodic else privacy
        val cap = if (event == Event.OFFSET) maxPeriodic else maxPrivacy
        if (q.size >= cap) q.removeFirst()
        q.addLast(line)
    }

    @Synchronized fun dump(): String = (privacy + periodic).joinToString("\n")
    @Synchronized fun clear() { periodic.clear(); privacy.clear() }

    companion object {
        const val VERSION = "c1"
        const val DUMP_KEY = "composite_trace"
        const val MAX_PERIODIC = 40
        const val MAX_PRIVACY = 24
    }
}
