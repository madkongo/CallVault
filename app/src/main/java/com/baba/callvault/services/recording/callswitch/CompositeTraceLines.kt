/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.utils.safelog.SafeLine

/**
 * The recorder composite's own records (`CompositeTrace`, key `composite_trace`) as the tester's typed always-on lines (G02-D3). Our own recorder's text is parsed into
 * typed arguments, never skeleton-printed: a line that does not parse is dropped, never logged as text. Read at a call's end, in the handoff path from the takeover trace
 * dump (which carries these lines after its own) and in direct mode from the `composite_trace` dump.
 */
object CompositeTraceLines {
    private const val VERSION = "c1"

    fun parse(dump: String?): List<SafeLine> = dump.orEmpty().lineSequence().mapNotNull(::one).toList()

    private fun one(line: String): SafeLine? {
        val p = line.split(';')
        if (p.size != 7 || p[0] != VERSION) return null
        val a = p[3].toLongOrNull() ?: return null
        val b = p[4].toLongOrNull() ?: return null
        val c = p[5].toLongOrNull() ?: return null
        val d = p[6].toLongOrNull() ?: return null
        return when (p[1]) {
            "OFFSET" -> {
                val sides = p[2].split(':')
                val near = sides.getOrNull(0)?.let { n -> SideSource.entries.firstOrNull { it.name == n } } ?: return null
                val far = sides.getOrNull(1)?.let { n -> SideSource.entries.firstOrNull { it.name == n } } ?: return null
                CallSwitchLog.compositeOffset(near, far, a, b.toDouble(), c.toInt(), d.toInt())
            }
            "SINK_CLOSED" -> CallSwitchLog.sinkClosed(reason(p[2]) ?: return null, a.toInt(), b.toInt())
            "SINK_PRIVACY" -> CallSwitchLog.sinkPrivacy(reason(p[2]) ?: return null, a)
            else -> null
        }
    }

    private fun reason(word: String) = SinkPrivacyGuard.CloseReason.entries.firstOrNull { it.name == word }
}
