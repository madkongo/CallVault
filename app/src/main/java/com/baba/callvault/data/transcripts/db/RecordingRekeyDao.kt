/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

/**
 * Moves everything this database holds for one recording from its old display name to a new one, in a single
 * transaction (C100). Used when a file manager renamed the file: the call is the same, only its name changed.
 *
 * Plain UPDATEs: the full-text indexes are views over their content tables and follow through Room's triggers.
 */
@Dao
abstract class RecordingRekeyDao {

    /** How many rows of any kind this database holds under [displayName]. */
    @Query(
        "SELECT " +
            "(SELECT COUNT(*) FROM transcripts WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM transcript_segments WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM recording_notes WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM recording_waveforms WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM call_summaries WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM speaker_turns WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM recording_tags WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM recording_favourites WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM recording_flags WHERE displayName = :displayName) + " +
            "(SELECT COUNT(*) FROM recording_labels WHERE displayName = :displayName)"
    )
    abstract suspend fun rowsFor(displayName: String): Int

    @Query("UPDATE transcripts SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun transcripts(from: String, to: String)

    @Query("UPDATE transcript_segments SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun segments(from: String, to: String)

    @Query("UPDATE recording_notes SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun notes(from: String, to: String)

    @Query("UPDATE recording_waveforms SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun waveforms(from: String, to: String)

    @Query("UPDATE call_summaries SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun summaries(from: String, to: String)

    @Query("UPDATE speaker_turns SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun speakerTurns(from: String, to: String)

    @Query("UPDATE recording_tags SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun tags(from: String, to: String)

    @Query("UPDATE recording_favourites SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun favourites(from: String, to: String)

    @Query("UPDATE recording_flags SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun flags(from: String, to: String)

    @Query("UPDATE recording_labels SET displayName = :to WHERE displayName = :from")
    protected abstract suspend fun labels(from: String, to: String)

    /**
     * Re-keys every table, all or nothing. Refuses (returns false, changes nothing) when [to] already holds data of its
     * own: two calls' notes are never merged by a guess. Returns true when nothing was held under [from] too.
     */
    @Transaction
    open suspend fun rekey(from: String, to: String): Boolean {
        if (rowsFor(to) > 0) return false
        transcripts(from, to)
        segments(from, to)
        notes(from, to)
        waveforms(from, to)
        summaries(from, to)
        speakerTurns(from, to)
        tags(from, to)
        favourites(from, to)
        flags(from, to)
        labels(from, to)
        return true
    }
}
