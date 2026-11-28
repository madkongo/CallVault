/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16-B round 2, M2 (BabApps #446): which length a row shows and whether its file is probed is ONE rule, [CallLogLength.forRow] plus
 * [DurationBackfill.needsProbe], the same for the list pass and the backfill. The table runs through BOTH real paths.
 *
 * | Row | stored | call log | merged | device copy | shown | probed |
 * |---|---|---|---|---|---|---|
 * | a | 12 | 30 | no | yes | 12 | no |
 * | b | – | 30 | no | yes | 30 | no |
 * | c | – | 30 | yes | yes | probe (10) | yes |
 * | d | – | – | no | yes | probe (10) | yes |
 * | e | – | – | no | no (Drive only) | – | no |
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DurationRuleTableTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = RecordingDatabase.get(context)
    private fun n(i: Int) = "20260101_10%02d00.000+0200_in_050111111$i.ogg".format(i)
    private val a = n(1); private val b = n(2); private val c = n(3); private val d = n(4); private val e = n(5)
    private val probed = ArrayList<String>()

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        db.recordingDao().getAll().forEach { db.recordingDao().deleteByName(it.displayName) }
        db.recordingDao().upsert(RecordingEntry(a, localUri = "content://dev/a", localSizeBytes = 1L, lastModified = 1L, durationSeconds = 12L, origin = RecordingOrigin.RECORDED))
        listOf(b, c, d).forEachIndexed { i, x -> db.recordingDao().upsert(RecordingEntry(x, localUri = "content://dev/$i", localSizeBytes = 1L + i, lastModified = 1L, origin = RecordingOrigin.RECORDED)) }
        db.recordingDao().upsert(RecordingEntry(e, driveUri = "content://drive/e", driveSizeBytes = 1L, lastModified = 1L, origin = RecordingOrigin.RECORDED))
        db.mergePartDao().insertAll(listOf(MergePartEntry(c, 1, "part.ogg", 0, 1, 0, 1, 1, 0, 0)))
        val logged = setOf(a, b, c).mapNotNull { RecordingsRepository.parseName(it).startedAtMillis }.toSet()
        RecordingsRepository.callLogOverride = { _, starts -> starts.filter { it in logged }.associateWith { CallDurationLookup.CallMatch(30L, true) } }
        RecordingsRepository.durationProbe = { _, uri -> probed += uri.toString(); 10_000L }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        RecordingsRepository.callLogOverride = null
        RecordingsRepository.durationProbe = null
        db.mergePartDao().deleteParts(c)
        db.recordingDao().getAll().forEach { db.recordingDao().deleteByName(it.displayName) }
    }

    @Test
    fun `the list pass follows the table`() = runBlocking {
        val shown = RecordingsRepository.listRecordings(context).associate { it.displayName to it.durationSeconds }

        assertEquals(mapOf(a to 12L, b to 30L, c to 10L, d to 10L, e to null), shown)
        assertEquals(setOf("content://dev/1", "content://dev/2"), probed.toSet())
    }

    @Test
    fun `the backfill follows the same table`() = runBlocking {
        DurationBackfill.run(context) { false }

        assertEquals(setOf("content://dev/1", "content://dev/2"), probed.toSet())
        assertEquals(10L, db.recordingDao().findByName(c)!!.durationSeconds)
        assertEquals(null, db.recordingDao().findByName(b)!!.durationSeconds)
    }
}
