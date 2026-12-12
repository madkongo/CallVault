/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The two isolation rules really reset what leaked between classes on 2026-11-27 (BabApps #470): a WorkManager with waiting
 * network-constrained work, catalog rows, and the seed flag. Each test plays the leaker, then calls what the rule calls between
 * tests, then checks what the next test would see.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IsolationRulesTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    class Idle(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result = Result.success()
    }

    private fun waitingRequest() = OneTimeWorkRequestBuilder<Idle>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).build()

    @Test
    fun `a WorkManager left with waiting work is cancelled and dropped, and the next one starts empty`() {
        val leaker = workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        val left = waitingRequest()
        leaker.enqueueUniqueWork("leak", ExistingWorkPolicy.REPLACE, left).result.get()
        assertFalse(leaker.getWorkInfoById(left.id).get()!!.state.isFinished)

        IsolatedWorkManagerRule.reset()

        assertNull("no WorkManager after the reset, as in a fresh JVM", WorkManagerImpl.getInstance())
        val next = workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        assertNotSame(leaker, next)
        assertTrue(next.getWorkInfosForUniqueWork("leak").get().isEmpty())
        val own = waitingRequest()
        next.enqueueUniqueWork("own", ExistingWorkPolicy.KEEP, own).result.get()
        assertEquals(listOf(own.id), next.getWorkInfosForUniqueWork("own").get().map { it.id })
    }

    @Test
    fun `reset with no WorkManager started does nothing`() {
        IsolatedWorkManagerRule.reset()
        IsolatedWorkManagerRule.reset()
        assertNull(WorkManagerImpl.getInstance())
    }

    @Test
    fun `catalog rows and the seed flag left by a test are gone for the next one`() = runBlocking {
        val leaked = RecordingDatabase.get(context)
        leaked.recordingDao().upsert(RecordingEntry("20260101_100000.000+0200_in_5550000.ogg", localUri = "content://x/1", origin = RecordingOrigin.RECORDED))
        RecordingsRepository.durationProbe = { _, _ -> 1L }

        IsolatedDbRule.reset()

        val next = RecordingDatabase.get(context)
        assertNotSame(leaked, next)
        assertTrue(next.recordingDao().getAll().isEmpty())
        assertFalse(CatalogSeed.seeding.value)
        assertNull(RecordingsRepository.durationProbe)
    }

    @Test
    fun `the rule deletes the files the singletons really open`() {
        RecordingDatabase.get(context).openHelper.writableDatabase
        TranscriptDatabase.get(context).openHelper.writableDatabase
        IsolatedDbRule.databases.forEach { (_, file) -> assertTrue("$file is the file get() opens", context.getDatabasePath(file).exists()) }

        IsolatedDbRule.reset()

        IsolatedDbRule.databases.forEach { (_, file) -> assertFalse("$file is deleted", context.getDatabasePath(file).exists()) }
    }

    @Test
    fun `an instance a test already holds is emptied, not closed, before the test`() = runBlocking {
        val held = RecordingDatabase.get(context)
        held.recordingDao().upsert(RecordingEntry("20260101_100000.000+0200_in_5550001.ogg", localUri = "content://x/2", origin = RecordingOrigin.RECORDED))

        val insideTheRule = object : Statement() {
            override fun evaluate() {
                // The rule's before-step has run: the held instance is still the open one, and it is empty.
                assertSame(held, IsolatedDbRule.current(RecordingDatabase::class.java))
                runBlocking { assertTrue(held.recordingDao().getAll().isEmpty()) }
            }
        }
        IsolatedDbRule().apply(insideTheRule, Description.EMPTY).evaluate()

        assertNull("closed and forgotten after the test", IsolatedDbRule.current(RecordingDatabase::class.java))
    }
}
