/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.health.CapturedGap
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * What the app does with the recorder's `direct gaps:` line when a carrier call ends (BabApps #569, #571): one always-on line with the numbers,
 * and the silences' places as the file's own `callvault.gaps[]`, unless the composite already published its gaps for this call (one publisher per
 * session). A clean call has no such line, so nothing is written for it.
 */
internal object DirectGapsCallEnd {

    /** Writes at most one log line and publishes at most one gap list; returns whether it found a line. */
    fun apply(diagnostics: String?, compositePublishedGaps: Boolean, log: (SafeLine) -> Unit, publishGaps: (List<CapturedGap>) -> Unit): Boolean {
        val g = RecorderHealthText.directGaps(diagnostics) ?: return false
        log(
            SafeLine.of(
                CallLines.ENG_CAPTURE_GAPS,
                Arg.count(g.reopens), Arg.count(g.probes), Arg.ms(g.deadMs), Arg.ms(g.filledMs), Arg.ms(g.splicedMs), Arg.ms(g.unrecoveredMs),
            ),
        )
        if (!compositePublishedGaps && g.spans.isNotEmpty()) publishGaps(g.spans)
        return true
    }

    /** [apply] with the real log and the real gap store; [context] is null when the app has none (nothing is written then, but the gaps are still published). */
    fun record(context: android.content.Context?, diagnostics: String?, compositePublishedGaps: Boolean, sessionId: Long) {
        apply(
            diagnostics, compositePublishedGaps,
            { line -> context?.let { com.baba.callvault.system.diagnostics.CallEndLog.record(it, line) } },
            { com.baba.callvault.data.health.CapturedGaps.publish(sessionId, it) },
        )
    }
}
