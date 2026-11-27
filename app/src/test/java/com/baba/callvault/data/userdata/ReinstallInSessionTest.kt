/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.net.Uri
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #431 round 3, N2: a reinstall with more than 200 sidecars is reconciled to the end in the SAME session, by a worker queued at seeding. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReinstallInSessionTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val io = FakeSidecarFolderIo()
    private val names = (0 until 450).map { "2025%02d%02d_1010%02d.000+0200_in_050%04d.ogg".format(1 + it % 12, 1 + it % 28, it % 60, it) }

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        System.clearProperty(UserSidecarBackfill.DISABLE_PROPERTY) // this test is about the scheduling itself
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        RecordingDatabase.get(context).recordingDao().getAll().forEach { RecordingDatabase.get(context).recordingDao().deleteByName(it.displayName) }
        names.forEachIndexed { i, n ->
            io.put(device, n, "audio")
            io.put(device, n.substringBeforeLast('.') + ".json", UserBlockFormat.write(null, UserBlock(null, i % 10 == 0, emptyList(), 3, 0L)))
        }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        System.setProperty(UserSidecarBackfill.DISABLE_PROPERTY, "true")
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        names.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        RecordingDatabase.get(context).recordingDao().getAll().forEach { RecordingDatabase.get(context).recordingDao().deleteByName(it.displayName) }
    }

    @Test
    fun `seeding 450 calls restores every star without waiting for a new process start`() = runBlocking {
        seedAndCheck(context, names.map { RecordingEntry(it, localUri = "$device/document/$it", localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED) })

        val tdb = TranscriptDatabase.get(context)
        val starred = names.filterIndexed { i, _ -> i % 10 == 0 }
        // The rest is worked off by the worker that seeding queued, in this same session; give it a bounded time.
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < deadline && !starred.all { tdb.favouriteDao().isFavourite(it) }) Thread.sleep(POLL_MS)
        assertTrue("every star is back: ${starred.count { tdb.favouriteDao().isFavourite(it) }} of ${starred.size}", starred.all { tdb.favouriteDao().isFavourite(it) })
    }

    private companion object {
        const val WAIT_MS = 60_000L
        const val POLL_MS = 200L
    }
}
