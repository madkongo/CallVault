/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.TranscriptRekey
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #689: a recording's playback level goes with its delete and follows its rename, with or without transcripts.db. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackLevelsLifecycleTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val loud = PlaybackLevel.of(150, true)

    @Before
    fun setUp() = PlaybackLevels.clearForTest(context)

    @After
    fun tearDown() = PlaybackLevels.clearForTest(context)

    @Test
    fun `a delete takes the level even before the first transcription`() = runBlocking {
        assertFalse(TranscriptDatabase.exists(context))
        PlaybackLevels.set(context, "a.ogg", loud)
        PlaybackLevels.set(context, "other.ogg", loud)

        TranscriptCascade.deleteFor(context, listOf("a.ogg"), CascadeReason.USER_DELETE)

        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "a.ogg"))
        assertEquals("another recording keeps its level", loud, PlaybackLevels.get(context, "other.ogg"))
    }

    @Test
    fun `a rename moves the level when there is no transcripts database`() = runBlocking {
        assertFalse(TranscriptDatabase.exists(context))
        PlaybackLevels.set(context, "old.ogg", loud)

        assertEquals(true, TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(loud, PlaybackLevels.get(context, "new.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "old.ogg"))
    }

    @Test
    fun `a rename that moved the data moves the level`() = runBlocking {
        TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry("old.ogg", TranscriptState.DONE, updatedAt = 1L))
        PlaybackLevels.set(context, "old.ogg", loud)

        assertEquals(true, TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(loud, PlaybackLevels.get(context, "new.ogg"))
    }

    @Test
    fun `a refused rename leaves the level with the data under the old name`() = runBlocking {
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(TranscriptEntry("old.ogg", TranscriptState.DONE, updatedAt = 1L))
        dao.upsertTranscript(TranscriptEntry("new.ogg", TranscriptState.DONE, updatedAt = 1L))
        PlaybackLevels.set(context, "old.ogg", loud)

        assertEquals(false, TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(loud, PlaybackLevels.get(context, "old.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "new.ogg"))
    }

    @Test
    fun `a rename moves an old-form level, which reads in the new scale`() = runBlocking {
        context.getSharedPreferences("cv_playback_levels", Context.MODE_PRIVATE).edit().putString("old.ogg", "50|1").commit()

        assertEquals(true, TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(PlaybackLevel(150, true), PlaybackLevels.get(context, "new.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "old.ogg"))
    }
}
