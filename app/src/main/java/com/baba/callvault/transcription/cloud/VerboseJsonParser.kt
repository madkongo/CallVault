/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.utils.AppLogger
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Reads an OpenAI-style `verbose_json` transcription: `segments[]` of `{start, end, text}` in seconds.
 *
 * Timings are not optional here. A transcript row is tapped to seek, and the speaker labeller lines
 * rows up against the energy turns by time, so text with no times is refused rather than stored.
 */
object VerboseJsonParser {

    private const val TOLERANCE_MS = 1000L
    private enum class Reason { COUNT_MISMATCH, TEXT_MISMATCH, TIMING, BAD_FIELD }

    private const val MS_PER_SECOND = 1000.0

    /**
     * What came back.
     *
     * @param hasSegmentsField whether the response carried a `segments` array at all — the Test
     *   button's question, since one second of silence rightly yields an empty one.
     */
    data class Result(val segments: List<TranscriptSegment>, val hasSegmentsField: Boolean, val text: String)

    /** Parses without judging; throws [JSONException] on a body that is not a JSON object. */
    fun read(body: String): Result {
        val json = JSONObject(body)
        val text = json.optString("text", "").trim()
        val array: JSONArray = json.optJSONArray("segments") ?: return Result(emptyList(), false, text)
        val segments = (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val segmentText = item.optString("text", "").trim()
            if (segmentText.isEmpty()) return@mapNotNull null
            val start = item.optDouble("start", Double.NaN)
            val end = item.optDouble("end", Double.NaN)
            if (start.isNaN() || end.isNaN() || start < 0) return@mapNotNull null
            val startMs = (start * MS_PER_SECOND).toLong()
            TranscriptSegment(
                startMs = startMs,
                endMs = maxOf(startMs, (end * MS_PER_SECOND).toLong()),
                text = segmentText,
            )
        }
        val timed = when (val words = json.opt("words")) {
            null -> segments
            is JSONArray -> withWords(segments, words) ?: segments
            else -> reject(Reason.BAD_FIELD) ?: segments
        }
        return Result(timed, hasSegmentsField = true, text = text)
    }

    private fun reject(reason: Reason): Nothing? {
        AppLogger.w("CV:CloudTranscribe", "Word timings rejected: $reason")
        return null
    }

    // Word text can lack punctuation and spacing. Keep slices of the original segment and
    // accept the timing track only if every word lines up, in order, without losing any text.
    private fun withWords(segments: List<TranscriptSegment>, words: JSONArray): List<TranscriptSegment>? {
        var index = 0
        var previousEnd = 0L
        val timed = segments.map { segment ->
            val parts = mutableListOf<TranscriptSegment>()
            var cursor = 0
            while (cursor < segment.text.length) {
                if (index == words.length()) return reject(Reason.COUNT_MISMATCH)
                val item = words.optJSONObject(index++) ?: return reject(Reason.BAD_FIELD)
                val word = item.opt("word") as? String ?: return reject(Reason.BAD_FIELD)
                val start = (item.opt("start") as? Number)?.toDouble() ?: return reject(Reason.BAD_FIELD)
                val end = (item.opt("end") as? Number)?.toDouble() ?: return reject(Reason.BAD_FIELD)
                if (!start.isFinite() || !end.isFinite()) return reject(Reason.BAD_FIELD)

                // Word and segment times are estimated separately. Keep a fully overlapped
                // word as a zero-length part so it cannot borrow another speaker's time.
                val earliest = maxOf(segment.startMs, previousEnd)
                if (end < start || start < (earliest - TOLERANCE_MS) / MS_PER_SECOND ||
                    end > (segment.endMs.toDouble() + TOLERANCE_MS) / MS_PER_SECOND
                ) return reject(Reason.TIMING)
                val from = maxOf(earliest, (start * MS_PER_SECOND).toLong()).coerceAtMost(segment.endMs)
                val to = (end * MS_PER_SECOND).toLong().coerceIn(from, segment.endMs)
                val letters = word.filter { it.isLetterOrDigit() }
                if (letters.isEmpty()) return reject(Reason.BAD_FIELD)
                val begin = cursor
                for (letter in letters) {
                    while (cursor < segment.text.length && !segment.text[cursor].isLetterOrDigit()) cursor++
                    if (cursor == segment.text.length || !segment.text[cursor].equals(letter, ignoreCase = true)) {
                        return reject(Reason.TEXT_MISMATCH)
                    }
                    cursor++
                }
                while (cursor < segment.text.length && !segment.text[cursor].isLetterOrDigit()) cursor++
                parts += TranscriptSegment(from, to, segment.text.substring(begin, cursor))
                previousEnd = to
            }
            segment.copy(parts = parts)
        }
        return if (index == words.length()) timed else reject(Reason.COUNT_MISMATCH)
    }

    /**
     * The segments of one chunk, times relative to that chunk.
     *
     * @throws CloudError NO_SEGMENTS when there are words but no timed segments for them.
     *   Silence (no words at all) is an empty list, not an error.
     */
    fun segments(body: String, service: String): List<TranscriptSegment> {
        val result = try {
            read(body)
        } catch (e: JSONException) {
            throw CloudError(CloudError.Kind.REJECTED, "$service sent an answer that is not JSON.")
        }
        if (result.segments.isNotEmpty()) return result.segments
        if (!result.hasSegmentsField || result.text.isNotEmpty()) throw CloudError.noSegments(service)
        return emptyList()
    }
}
