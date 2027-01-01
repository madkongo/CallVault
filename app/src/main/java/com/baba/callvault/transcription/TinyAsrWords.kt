/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription

import org.json.JSONArray

/**
 * Turns TinyASR's timed words into transcript lines.
 *
 * The engine returns words, not sentences, so the lines are cut here: after a sentence's closing mark, at a pause of
 * [LINE_GAP_MS], and at [MAX_LINE_MS] when neither comes. Shorter pauses inside a line become its
 * [TranscriptSegment.parts], the places [SpeakerSeamSplit] may cut when the speaker changes there.
 *
 * Pure, so it is tested without the native library.
 */
object TinyAsrWords {

    /** The silence the native side puts before the audio; its times include it. Keep equal to LEAD_SAMPLES there. */
    private const val LEAD_MS = 500L

    /** A pause this long ends the line whatever the punctuation says. */
    private const val LINE_GAP_MS = 1_500L

    /** A pause where a speaker may have changed: the minimum silence whisper's VAD is given (whispercv.cpp). */
    private const val SEAM_GAP_MS = 500L

    /** Longest line, so unpunctuated speech still gives lines one can tap. Cut at the next word. */
    private const val MAX_LINE_MS = 15_000L

    private const val MS_PER_SECOND = 1000.0
    private const val SENTENCE_ENDS = ".?!。？！।؟۔…"

    /** [joined]: written without a space before it, as in Chinese. */
    private data class Word(val startMs: Long, val endMs: Long, val text: String, val joined: Boolean)

    /** [json] as lines in order, timed from the start of the audio that was passed in. */
    fun segments(json: String): List<TranscriptSegment> {
        val lines = mutableListOf<MutableList<Word>>()
        for (word in parse(json)) {
            val line = lines.lastOrNull()
            if (line == null || endsLine(line, word)) lines += mutableListOf(word) else line += word
        }
        return lines.map(::toSegment)
    }

    private fun parse(json: String): List<Word> {
        val pieces = JSONArray(json)
        return (0 until pieces.length()).flatMap { p ->
            val piece = pieces.getJSONArray(p)
            (0 until piece.length()).mapNotNull { w ->
                val word = piece.getJSONObject(w)
                val text = word.getString("text").trim()
                if (text.isEmpty()) return@mapNotNull null
                val start = ms(word.getDouble("start"))
                Word(start, ms(word.getDouble("end")).coerceAtLeast(start), text, word.optBoolean("join"))
            }
        }
    }

    private fun ms(seconds: Double): Long = ((seconds * MS_PER_SECOND).toLong() - LEAD_MS).coerceAtLeast(0L)

    private fun endsLine(line: List<Word>, next: Word): Boolean {
        val last = line.last()
        if (next.startMs - last.endMs >= LINE_GAP_MS) return true
        // A joined word is a piece of the word or phrase before it ("3" "." "5"), so a mark there closes nothing,
        // except in scripts written without spaces, whose own marks are never part of a number.
        val closed = last.text.last() in SENTENCE_ENDS && (!next.joined || last.text.last() != '.')
        return closed || (!next.joined && next.endMs - line.first().startMs > MAX_LINE_MS) ||
            next.endMs - line.first().startMs > 2 * MAX_LINE_MS
    }

    private fun toSegment(words: List<Word>): TranscriptSegment {
        val parts = mutableListOf<MutableList<Word>>()
        for (word in words) {
            val part = parts.lastOrNull()
            if (part == null || word.startMs - part.last().endMs >= SEAM_GAP_MS) parts += mutableListOf(word) else part += word
        }
        val line = plain(words)
        return if (parts.size < 2) line else line.copy(parts = parts.map(::plain))
    }

    private fun plain(words: List<Word>) = TranscriptSegment(
        startMs = words.first().startMs,
        endMs = words.last().endMs,
        text = buildString { words.forEach { if (isNotEmpty() && !it.joined) append(' '); append(it.text) } },
    )
}
