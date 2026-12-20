/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #688: the list reads every note in one query, keyed by recording name. Its own in-memory database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingNotesQueryTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: TranscriptDatabase

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, TranscriptDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    @Test
    fun `every note is listed by its recording and follows a change and a delete`() = runBlocking {
        db.noteDao().upsertNote(RecordingNoteEntry("a.ogg", "call back Monday"))
        db.noteDao().upsertNote(RecordingNoteEntry("b.ogg", "parts ordered"))
        assertEquals(mapOf("a.ogg" to "call back Monday", "b.ogg" to "parts ordered"), RecordingExtrasRepository.notesOf(db).first())

        db.noteDao().upsertNote(RecordingNoteEntry("a.ogg", "called, done"))
        db.noteDao().deleteNote("b.ogg")
        assertEquals(mapOf("a.ogg" to "called, done"), RecordingExtrasRepository.notesOf(db).first())
    }
}
