/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.system.storage.RetentionSweepWorker
import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G17-C (design review r2 M5-5, carry "worker skip in ONE central place"): the WorkManager factory the app installs skips every
 * database worker while a database is newer than this build, with a success that says so (`skipped=newer_data`, no retry), and
 * leaves the publishers (which put recordings into the folder) running. Built through WorkManager's own builder with the factory,
 * the same path production takes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewerDataWorkerFactoryTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun makeRecordingsNewer() {
        RecordingDatabase.build(context, "recordings.db").apply { openHelper.writableDatabase; close() }
        SQLiteDatabase.openDatabase(context.getDatabasePath("recordings.db").path, null, SQLiteDatabase.OPEN_READWRITE)
            .use { it.version = RecordingDatabase.SCHEMA_VERSION + 1 }
    }

    private inline fun <reified W : ListenableWorker> build(): ListenableWorker =
        TestListenableWorkerBuilder<W>(context).setWorkerFactory(NewerDataWorkerFactory).build()

    /** The real factory asked for [name]; WorkManager's test builder checks the returned type, so the stand-in is the type. */
    private var fromFactory: ListenableWorker? = null

    private fun skippedFor(name: String): ListenableWorker =
        TestListenableWorkerBuilder<SkippedForNewerDataWorker>(context).setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                NewerDataWorkerFactory.createWorker(appContext, name, workerParameters).also { fromFactory = it }
        }).build()

    @Test
    fun `a database worker is skipped with a success that says why while the data is newer`() {
        makeRecordingsNewer()
        val worker = skippedFor(RetentionSweepWorker::class.java.name)
        assertTrue("the factory itself must answer with the stand-in (not WorkManager's fallback): $fromFactory", fromFactory is SkippedForNewerDataWorker)
        val result = worker.startWork().get()
        assertTrue("a skip is a success, never a retry: $result", result is ListenableWorker.Result.Success)
        assertEquals(NewerDataSkips.OUTPUT_VALUE, (result as ListenableWorker.Result.Success).outputData.getString(NewerDataSkips.OUTPUT_KEY))
    }

    @Test
    fun `a publisher keeps running while the data is newer`() {
        makeRecordingsNewer()
        assertTrue(build<CutOffRescueWorker>() is CutOffRescueWorker)
    }

    @Test
    fun `r2 M2 - a held database skips the database workers too`() {
        makeRecordingsNewer()
        val dir = context.getDatabasePath("recordings.db").parentFile!!
        java.io.File(dir, "recordings.db-wal").writeBytes(byteArrayOf(1))
        assertTrue(java.io.File(dir, "recordings.db").renameTo(java.io.File(dir, "recordings.db.moved-away"))) // a live -wal with no main file
        skippedFor(RetentionSweepWorker::class.java.name)
        assertTrue("got $fromFactory", fromFactory is SkippedForNewerDataWorker)
    }

    @Test
    fun `nothing is skipped when the data is readable`() {
        assertTrue(build<RetentionSweepWorker>() is RetentionSweepWorker)
    }
}
