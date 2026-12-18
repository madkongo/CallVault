/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.server.speakers.SpeakerTurn
import com.baba.callvault.transcription.SpeakerLabeller
import com.baba.callvault.transcription.SpeakerTurnLines
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.utils.AppLogger

internal object CloudWordLines {
    fun merge(segments: List<TranscriptSegment>, turns: List<SpeakerTurn>): List<TranscriptSegment> {
        val lines = mutableListOf<TranscriptSegment>()
        val pending = mutableListOf<TranscriptSegment>()
        var splits = 0
        for (segment in segments) {
            val pieces = split(segment, turns)
            if (pieces.isEmpty()) {
                pending += segment.copy(parts = emptyList())
            } else {
                // The ordinary merger absorbs unassigned speech into its neighbour. Keep split rows
                // separate so a word spanning both speakers can retain its own null label.
                lines += SpeakerTurnLines.merge(pending, turns)
                pending.clear()
                lines += pieces
                splits++
            }
        }
        lines += SpeakerTurnLines.merge(pending, turns)
        val words = if (segments.any { it.parts.isNotEmpty() }) "yes" else "no"
        AppLogger.i("CV:CloudTranscribe", "Cloud word times present $words, segments split $splits")
        return lines
    }

    private fun split(segment: TranscriptSegment, turns: List<SpeakerTurn>): List<TranscriptSegment> {
        val words = segment.parts
        if (turns.isEmpty() || words.size < 2) return emptyList()
        val sides = words.map { SpeakerLabeller.label(turns, it.startMs, it.endMs) }
        if (sides.filterNotNull().distinct().size < 2) return emptyList()

        return buildList {
            var first = 0
            for (i in words.indices) {
                // Two unassigned words together could acquire a label from the gap between them.
                if (sides[i] != null && sides[i] == sides.getOrNull(i + 1)) continue
                val text = words.subList(first, i + 1).joinToString("") { it.text }.trim()
                add(TranscriptSegment(words[first].startMs, words[i].endMs, text))
                first = i + 1
            }
        }
    }
}
