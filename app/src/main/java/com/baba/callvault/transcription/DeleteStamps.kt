/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.baba.callvault.data.transcripts.db.TranscriptDatabase

/**
 * The only way G10 reads G11's `text_delete_stamps` (G10 §2.7, r2 N2: this breaks the merge cycle).
 *
 * | state of the database | answer |
 * |---|---|
 * | no transcript database at all | [None] (a real "nothing deleted"; the database is never created to ask) |
 * | schema below G11-A2's v15: no table (checked once per process, through the schema version constant A2 raises) | [None] |
 * | table present, no row | [None] |
 * | table present, a row | [Read] |
 * | the query throws | [Unread]: never "no" (§0b Q5) |
 *
 * G11-A2 installs [reader] with its Room query and raises the schema; nothing in G10 changes then.
 */
object DeleteStamps {

    enum class Kind { TRANSCRIPT, SUMMARY }

    sealed interface Answer
    data class Read(val id: Long) : Answer
    data object None : Answer
    data object Unread : Answer

    /** The two queries over `text_delete_stamps`. Return null for "no row"; throw when they cannot read. */
    interface Reader {
        suspend fun newestId(context: Context, name: String, kind: Kind): Long?
        suspend fun maxId(context: Context): Long?
    }

    /** The schema version that creates `text_delete_stamps` (G11-A2's migration). */
    const val STAMPS_SINCE_VERSION = 15

    private val tableInSchema: Boolean = TranscriptDatabase.SCHEMA_VERSION >= STAMPS_SINCE_VERSION

    /** G11-A2's Room reader. Null until then, which with the schema check above answers None. */
    @Volatile var reader: Reader? = null

    @VisibleForTesting
    @Volatile internal var tableOverrideForTest: Boolean? = null

    private val available: Boolean get() = tableOverrideForTest ?: tableInSchema

    suspend fun newestId(context: Context, name: String, kind: Kind): Answer = ask(context) { it.newestId(context, name, kind) }

    suspend fun maxId(context: Context): Answer = ask(context) { it.maxId(context) }

    private suspend fun ask(context: Context, query: suspend (Reader) -> Long?): Answer {
        if (!available) return None
        if (!TranscriptDatabase.exists(context)) return None
        val r = reader ?: return None
        return try {
            query(r)?.let { Read(it) } ?: None
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Exception) {
            Unread
        }
    }
}
