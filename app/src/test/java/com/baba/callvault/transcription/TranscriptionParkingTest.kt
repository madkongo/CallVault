/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.cloud.TranscriptionService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit #16: a cloud run held back because mobile data is not allowed used to wait out WorkManager's back-off (up to
 * 5 hours) even after the switch was turned back on. Now it is parked as work that waits for an unmetered network, and
 * turning the switch on puts it back at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptionParkingTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val call = "20261106_101500_in_0501234567.ogg"

    @Before
    fun setUp() {
        TranscriptionRunGate.reset()
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        TranscriptionParking.all(context).forEach { TranscriptionParking.clear(context, it.key) }
        prefs.setTranscriptionService(TranscriptionService.GROQ)
        prefs.setTranscriptionCloudMobileData(false)
        TranscriptionWorker.isNetworkMeteredOverride = { true }
        runBlocking {
            com.baba.callvault.data.recordings.RecordingCatalog.recordLocal(context, call, android.net.Uri.parse("content://dev/$call"), 900L, 5L, origin = RecordingOrigin.RECORDED)
        }
    }

    @After
    fun tearDown() {
        // stopNow() raises the engine's abort flag, which other tests in this JVM would read as a stop.
        TranscriptionWorker.isNetworkMeteredOverride = null
        prefs.setTranscriptionCloudMobileData(false)
    }

    private fun parkedInfos(key: String) =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(TranscriptionScheduler.PARKED_WORK_PREFIX + key).get()

    private fun runDeferredWorker(input: androidx.work.Data): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<TranscriptionWorker>(context).setInputData(input).build().doWork()
    }

    private val namedInput get() = workDataOf(
        TranscriptionWorker.KEY_DISPLAY_NAME to call,
        TranscriptionWorker.KEY_USER_REQUESTED to true,
        TranscriptionWorker.KEY_LANGUAGE to "he",
    )

    @Test
    fun `a run is keyed by its recording, and the queue drain has a key of its own`() {
        val named = TranscriptionParking.Parked(call, "he", userRequested = true, service = null, afterCall = false)
        val drain = TranscriptionParking.Parked(null, null, userRequested = false, service = null, afterCall = false)
        assertNotEquals(named.key, drain.key)
        assertTrue(named.key.contains(call))
        assertEquals(named.key, named.copy(language = "en").key)
    }

    @Test
    fun `a parked run is remembered with everything needed to start it again`() {
        val parked = TranscriptionParking.Parked(call, "he", userRequested = true, service = "groq", afterCall = false)
        TranscriptionParking.park(context, parked)

        assertEquals(listOf(parked), TranscriptionParking.all(context))
        TranscriptionParking.clear(context, parked.key)
        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `a parked Drive-only tap is remembered as Drive-only (G10-F2 r1)`() {
        val parked = TranscriptionParking.Parked(call, "he", userRequested = true, service = null, afterCall = false, driveOnly = true)
        TranscriptionParking.park(context, parked)

        assertEquals(listOf(parked), TranscriptionParking.all(context))
        assertTrue(TranscriptionParking.all(context).single().driveOnly)
    }

    @Test
    fun `a deferred run is parked as work that waits for an unmetered network, not retried on back-off`() {
        val result = runDeferredWorker(namedInput)

        assertEquals(ListenableWorker.Result.success(), result)
        val key = TranscriptionParking.all(context).single().key
        val info = parkedInfos(key).single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals(NetworkType.UNMETERED, info.constraints.requiredNetworkType)
    }

    @Test
    fun `turning mobile data on puts the parked run back at once, allowed on mobile data`() {
        runDeferredWorker(namedInput)
        val key = TranscriptionParking.all(context).single().key

        prefs.setTranscriptionCloudMobileData(true)
        val released = runBlocking { TranscriptionScheduler.releaseParkedNow(context) }

        assertEquals(1, released)
        val info = parkedInfos(key).single { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(NetworkType.NOT_ROAMING, info.constraints.requiredNetworkType)
    }

    @Test
    fun `turning mobile data off again keeps the parked run waiting for Wi-Fi`() {
        runDeferredWorker(namedInput)
        val key = TranscriptionParking.all(context).single().key

        runBlocking { TranscriptionScheduler.releaseParkedNow(context) }

        assertEquals(NetworkType.UNMETERED, parkedInfos(key).single { it.state == WorkInfo.State.ENQUEUED }.constraints.requiredNetworkType)
    }

    @Test
    fun `a parked run that starts is no longer parked`() {
        runDeferredWorker(namedInput)
        val parked = TranscriptionParking.all(context).single()
        TranscriptionWorker.isNetworkMeteredOverride = { false }

        runDeferredWorker(namedInput)

        assertTrue("it is running now, not waiting", TranscriptionParking.all(context).none { it.key == parked.key })
    }

    @Test
    fun `releasing with nothing parked does nothing`() {
        assertEquals(0, runBlocking { TranscriptionScheduler.releaseParkedNow(context) })
    }

    @Test
    fun `stopping transcription also forgets the parked runs, so a later switch does not revive them`() = runBlocking {
        runDeferredWorker(namedInput)
        val key = TranscriptionParking.all(context).single().key

        TranscriptionScheduler.stopNow(context)
        prefs.setTranscriptionCloudMobileData(true)
        val released = runBlocking { TranscriptionScheduler.releaseParkedNow(context) }

        assertEquals(0, released)
        assertTrue(TranscriptionParking.all(context).isEmpty())
        assertTrue(parkedInfos(key).none { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `a parked run whose recording is gone is dropped, not started`() = runBlocking {
        runDeferredWorker(namedInput)
        val key = TranscriptionParking.all(context).single().key
        com.baba.callvault.data.recordings.RecordingCatalog.removeName(context, call, CascadeReason.USER_DELETE)

        prefs.setTranscriptionCloudMobileData(true)
        val released = TranscriptionScheduler.releaseParkedNow(context)

        assertEquals(0, released)
        assertTrue("forgotten", TranscriptionParking.all(context).isEmpty())
        assertTrue(parkedInfos(key).none { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `asking for the same call again supersedes its parked run, so it is not transcribed twice`() = runBlocking {
        runDeferredWorker(namedInput)
        val key = TranscriptionParking.all(context).single().key

        TranscriptionScheduler.runNow(context, displayName = call, userRequested = true)

        assertTrue(TranscriptionParking.all(context).isEmpty())
        assertTrue(parkedInfos(key).none { it.state == WorkInfo.State.ENQUEUED })
    }
}
