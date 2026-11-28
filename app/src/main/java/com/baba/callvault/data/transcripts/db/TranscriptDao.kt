/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** A transcript together with its segments. */
data class TranscriptWithSegments(
    @Embedded val transcript: TranscriptEntry,
    @Relation(parentColumn = "displayName", entityColumn = "displayName")
    val segmentsUnordered: List<TranscriptSegmentEntry>
) {
    /**
     * Room cannot express ORDER BY inside a @Relation, so the ordering is applied once here rather
     * than being left to every caller to remember.
     */
    val segments: List<TranscriptSegmentEntry>
        get() = segmentsUnordered.sortedBy { it.startMs }
}

/** One search result per recording: which call, where in it, and the text that matched. */
data class TranscriptSearchHit(
    val displayName: String,
    val startMs: Long,
    val snippet: String
)

@Dao
interface TranscriptDao {

    @Upsert
    suspend fun upsertTranscript(entry: TranscriptEntry)

    @Transaction
    @Query("SELECT * FROM transcripts WHERE displayName = :displayName")
    fun observe(displayName: String): Flow<TranscriptWithSegments?>

    /** One-shot read of a single transcript's row, without its segments. */
    @Query("SELECT * FROM transcripts WHERE displayName = :displayName")
    suspend fun findTranscript(displayName: String): TranscriptEntry?

    @Query("SELECT displayName FROM transcripts WHERE state = :state")
    suspend fun displayNamesWithState(state: TranscriptState): List<String>

    /** The recordings whose last run ended FAILED with exactly [cause] as its stored code (W3-G13 §16.5: the http OK). */
    @Query("SELECT displayName FROM transcripts WHERE state = 'failed' AND errorMessage = :cause")
    suspend fun displayNamesFailedWith(cause: String): List<String>

    /**
     * Puts [displayName] back in the queue only while it is still FAILED with [cause]: 1 when it did, 0 when another caller
     * (or a run) got there first. So a re-queue happens once per failure however often it is asked for.
     */
    @Query("UPDATE transcripts SET state = 'queued', errorMessage = NULL, updatedAt = :updatedAt WHERE displayName = :displayName AND state = 'failed' AND errorMessage = :cause")
    suspend fun requeueIfFailedWith(displayName: String, cause: String, updatedAt: Long): Int

    /**
     * How many transcripts are in [state], as a live count.
     *
     * COUNT in SQL rather than the size of a list of rows: the hub draws this as a badge beside a
     * card, and reading every transcript row to count them would make opening the app cost more the
     * more the user has transcribed — the same shape as the list-load regression that made a fresh
     * recording look missing.
     */
    @Query("SELECT COUNT(*) FROM transcripts WHERE state = :state")
    fun countWithState(state: TranscriptState): Flow<Int>

    /**
     * Every transcript row, without its segments, newest change first.
     *
     * **One query for the whole Transcripts page**, joined against the recordings catalog in memory
     * by whoever draws it. A row that asked this table about itself would put one database read
     * behind every visible row, which is the exact shape of the list-load regression that made a
     * freshly recorded call look missing as a library grew.
     *
     * Every state, not only DONE: a transcript that is waiting, running or failed is something the
     * page has to be able to say out loud, and it is one query cheaper to filter in Kotlin than to
     * ask twice. The row carries no segment text, so this stays one small row per recording however
     * long the calls were.
     *
     * Ordered by when the transcript last changed rather than when the call happened: this table
     * knows nothing about call times, and the join that does is in the other database.
     */
    @Query("SELECT * FROM transcripts ORDER BY updatedAt DESC")
    fun observeAllOrdered(): Flow<List<TranscriptEntry>>

    /**
     * Every transcript row, without its segments.
     *
     * Used to work out what still needs transcribing. That decision spans two databases, so it cannot
     * be a join and is composed in Kotlin instead; this returns one small row per *already
     * transcribed* recording rather than per segment, so it stays cheap as the library grows.
     */
    @Query("SELECT * FROM transcripts")
    suspend fun allTranscripts(): List<TranscriptEntry>

    /**
     * The state of every transcript row, with no bound arguments. Home maps this against the names it lists: binding
     * those names into an IN list made the query throw "too many SQL variables" on Android 11 (SQLite 3.28 caps a
     * statement at 999) for a library of a thousand recordings (C52). The table holds one small row per recording
     * that was ever transcribed, so reading it whole is cheaper than a thousand-argument query.
     */
    @Query("SELECT displayName, state FROM transcripts")
    fun observeStates(): Flow<List<TranscriptNameState>>

    /**
     * Overwrites a recording's segments in one transaction, so re-transcribing replaces rather than
     * appends. Without the delete, a second run would silently double every line.
     */
    @Transaction
    suspend fun replaceSegments(displayName: String, segments: List<TranscriptSegmentEntry>) {
        deleteSegments(displayName)
        insertSegments(segments)
    }

    /** Every segment of one recording, in order. Used when a merge moves a transcript. */
    @Query("SELECT * FROM transcript_segments WHERE displayName = :displayName ORDER BY startMs")
    suspend fun segmentsFor(displayName: String): List<TranscriptSegmentEntry>

    @Query("DELETE FROM transcript_segments WHERE displayName = :displayName")
    suspend fun deleteSegments(displayName: String)

    @Insert
    suspend fun insertSegments(segments: List<TranscriptSegmentEntry>)

    /**
     * Removes a transcript and its segments. Search rows follow automatically because the FTS table
     * is declared over the segments table as its content.
     *
     * This is the cascade: a cross-database foreign key to the recordings catalog is impossible, so
     * the deletion path must call this explicitly. If it does not, a deleted recording keeps a
     * searchable text of the conversation — a privacy defect, not an untidiness.
     */
    @Transaction
    suspend fun deleteFor(displayName: String) {
        deleteSegments(displayName)
        deleteTranscript(displayName)
    }

    @Query("DELETE FROM transcripts WHERE displayName = :displayName")
    suspend fun deleteTranscript(displayName: String)

    /**
     * Puts an EXISTING row back in the queue, with no error (G10 §2.5 system stop). Never inserts: a row the delete
     * cascade removed during the run stays removed (r2 item 4).
     */
    @Query("UPDATE transcripts SET state = 'queued', errorMessage = NULL, updatedAt = :updatedAt WHERE displayName = :displayName")
    suspend fun requeue(displayName: String, updatedAt: Long)

    /**
     * Full-text search across every stored transcript, collapsed to one hit per recording at its
     * earliest match.
     *
     * [query] is an FTS MATCH expression, not a literal: callers must quote user input before it
     * reaches here, or a stray quote typed naturally becomes a syntax error rather than a no-match.
     */
    @Query(
        """
        SELECT s.displayName AS displayName, MIN(s.startMs) AS startMs, s.text AS snippet
        FROM transcript_segments AS s
        JOIN transcript_segments_fts AS f ON f.rowid = s.id
        WHERE transcript_segments_fts MATCH :query
        GROUP BY s.displayName
        """
    )
    suspend fun search(query: String): List<TranscriptSearchHit>
}

/** One transcript row reduced to what a recording row's icon needs. */
data class TranscriptNameState(val displayName: String, val state: TranscriptState)
