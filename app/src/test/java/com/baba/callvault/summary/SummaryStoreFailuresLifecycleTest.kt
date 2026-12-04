/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pre-release LOW 117 (G10-D r3 L1): the count of failed summary stores ends with the name it was counted for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryStoreFailuresLifecycleTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() { SummaryStoreFailures.clearForTest(context) }

    @After
    fun tearDown() { SummaryStoreFailures.clearForTest(context) }

    private fun twoFailures(name: String) {
        SummaryStoreFailures.record(context, name)
        assertEquals(2, SummaryStoreFailures.record(context, name))
    }

    @Test
    fun `a delete starts the next recording of that name at zero`() = runBlocking {
        twoFailures("a.ogg"); SummaryStoreFailures.record(context, "other.ogg")

        TranscriptCascade.deleteFor(context, listOf("a.ogg"), CascadeReason.USER_DELETE)

        assertEquals(1, SummaryStoreFailures.record(context, "a.ogg"))
        assertEquals("another name is untouched", 2, SummaryStoreFailures.record(context, "other.ogg"))
    }

    @Test
    fun `a merge's retire of the parts clears their counts too`() = runBlocking {
        twoFailures("part.ogg")

        TranscriptCascade.deleteFor(context, listOf("part.ogg"), CascadeReason.MERGE_RETIRE_AFTER_CARRY)

        assertEquals(1, SummaryStoreFailures.record(context, "part.ogg"))
    }

    @Test
    fun `a rename that moved the data clears the old name's count`() = runBlocking {
        TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry("old.ogg", TranscriptState.DONE, updatedAt = 1L))
        twoFailures("old.ogg")

        assertEquals(true, TranscriptRekey.rename(context, "old.ogg", "new.ogg"))

        assertEquals(1, SummaryStoreFailures.record(context, "old.ogg"))
    }
}
