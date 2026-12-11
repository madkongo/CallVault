/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import org.json.JSONArray
import org.json.JSONObject

/**
 * The JSON in `trash_text.payload` (#539 part D). Every column is kept, segment ids included, so a restore is byte-identical (the
 * segment table is AUTOINCREMENT, so a trashed id is never handed out again). Speaker turns are NOT part of it: a transcript delete
 * does not remove them (contracts §6 note 4).
 *
 * [VERSION] is inside the JSON; a payload of another version, or one that does not parse, decodes to null, which the restore reads
 * as UNKNOWN (keep everything).
 */
internal object TextTrashPayload {

    const val VERSION = 1

    sealed interface Text {
        data class Transcript(val row: TranscriptEntry, val segments: List<TranscriptSegmentEntry>) : Text
        data class Summary(val row: CallSummaryEntry) : Text
    }

    /**
     * [hadAudio]: whether the recording was in the library when the text was trashed. False = a transcribe-only import (T4), whose
     * text IS the item and restores on its own; true or unknown (null, not written) = the text belongs to a recording, and restores
     * only while that recording is in the library (review M2).
     */
    fun encode(text: Text, hadAudio: Boolean? = null): String = JSONObject().apply {
        put("v", VERSION)
        if (hadAudio != null) put("hadAudio", hadAudio)
        when (text) {
            is Text.Transcript -> {
                put("transcript", transcriptJson(text.row))
                put("segments", JSONArray().apply { text.segments.forEach { put(segmentJson(it)) } })
            }
            is Text.Summary -> put("summary", summaryJson(text.row))
        }
    }.toString()

    /** Null when [json] is not a version-[VERSION] payload for [displayName] (unknown: the caller keeps it). */
    fun decode(json: String, displayName: String): Text? = runCatching {
        val o = JSONObject(json)
        if (o.optInt("v", -1) != VERSION) return null
        when {
            o.has("transcript") -> {
                val row = transcriptFrom(o.getJSONObject("transcript"), displayName)
                val array = o.getJSONArray("segments")
                Text.Transcript(row, (0 until array.length()).map { segmentFrom(array.getJSONObject(it), displayName) })
            }
            o.has("summary") -> Text.Summary(summaryFrom(o.getJSONObject("summary"), displayName))
            else -> null
        }
    }.getOrNull()

    /** The [encode] `hadAudio` of [json]; null when absent or unreadable (the stricter reading). */
    fun hadAudio(json: String): Boolean? = runCatching {
        val o = JSONObject(json)
        if (o.has("hadAudio")) o.getBoolean("hadAudio") else null
    }.getOrNull()

    private fun transcriptJson(t: TranscriptEntry) = JSONObject()
        .put("state", t.state.key)
        .put("modelId", t.modelId ?: JSONObject.NULL)
        .put("language", t.language ?: JSONObject.NULL)
        .put("updatedAt", t.updatedAt)
        .put("errorMessage", t.errorMessage ?: JSONObject.NULL)

    private fun transcriptFrom(o: JSONObject, name: String) = TranscriptEntry(
        displayName = name,
        state = TranscriptState.entries.first { it.key == o.getString("state") }, // an unknown state throws: unknown payload
        modelId = o.nullableString("modelId"),
        language = o.nullableString("language"),
        updatedAt = o.getLong("updatedAt"),
        errorMessage = o.nullableString("errorMessage"),
    )

    private fun segmentJson(s: TranscriptSegmentEntry) = JSONObject()
        .put("id", s.id)
        .put("startMs", s.startMs)
        .put("endMs", s.endMs)
        .put("text", s.text)
        .put("speaker", s.speaker ?: JSONObject.NULL)

    private fun segmentFrom(o: JSONObject, name: String) = TranscriptSegmentEntry(
        id = o.getLong("id"),
        displayName = name,
        startMs = o.getLong("startMs"),
        endMs = o.getLong("endMs"),
        text = o.getString("text"),
        speaker = o.nullableString("speaker"),
    )

    private fun summaryJson(s: CallSummaryEntry) = JSONObject()
        .put("document", s.document)
        .put("model", s.model)
        .put("createdAt", s.createdAt)
        .put("searchText", s.searchText)

    private fun summaryFrom(o: JSONObject, name: String) = CallSummaryEntry(
        displayName = name,
        document = o.getString("document"),
        model = o.getString("model"),
        createdAt = o.getLong("createdAt"),
        searchText = o.getString("searchText"),
    )

    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)
}
