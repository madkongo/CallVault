/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 H1: a `commit()` that returns false (a full disk) used to be reported as a successful hold, and the call was never
 * transcribed. Now the write reports it, the in-process view matches what is on disk, and the existing fallbacks run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ParkingCommitFailureTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val realPrefs = TranscriptionParking.prefsFor

    /** A store whose disk is full: the in-memory map takes the change (as Android's does) and `commit()` answers false. */
    private class FullDisk(private val real: SharedPreferences) : SharedPreferences by real {
        var failing = true
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
            private val inner = real.edit()
            override fun putString(key: String, value: String?) = apply { inner.putString(key, value) }
            override fun remove(key: String) = apply { inner.remove(key) }
            override fun commit(): Boolean { inner.apply(); return !failing }
            override fun apply() = inner.apply()
        }
    }

    private lateinit var disk: FullDisk
    private var logFailing = false
    private val blocker: java.io.File = java.io.File.createTempFile("cv-blocker", ".tmp")

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        script.next = { Outcome.SUCCESS }
        QueueTestKit.startWorkManager(workManagerRule, script)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> false }
        TranscriptionScheduler.nothingCanTranscribe = TranscriptionScheduler.realNothingCanTranscribe
        disk = FullDisk(realPrefs(context)).also { it.failing = false }
        TranscriptionParking.prefsFor = { disk }
        // The model hold log's disk: a path under a regular file cannot be created or opened, as on a full disk.
        val real = ModelHoldLog.fileFor
        ModelHoldLog.fileFor = { c -> if (logFailing) java.io.File(blocker, "log") else real(c) }
    }

    @After
    fun tearDown() {
        TranscriptionParking.prefsFor = realPrefs
        realPrefs(context).edit().clear().commit()
        ModelHoldLog.resetForTest(context)
        blocker.delete()
        QueueTestKit.reset(context)
    }

    private fun held(name: String) = TranscriptionParking.Parked(name, null, false, null, afterCall = true)

    private fun modelHeld(name: String) = held(name).copy(holdReason = TranscriptionParking.HoldReason.MODEL, heldAtMs = 1L)

    @Test
    fun `park reports a failed commit and leaves no record that is not on disk`() {
        disk.failing = true

        assertFalse(TranscriptionParking.park(context, held("a.ogg")))

        assertTrue("an in-process record that the disk does not have", TranscriptionParking.all(context).isEmpty())
        assertTrue(QueueTestKit.timeline(context).contains("transcription hold record not written"))
    }

    @Test
    fun `park reports success when the commit succeeds`() {
        assertTrue(TranscriptionParking.park(context, held("a.ogg")))
        assertEquals(1, TranscriptionParking.all(context).size)
    }

    @Test
    fun `a model hold whose line cannot be written is reported as not written and leaves no record`() {
        logFailing = true

        assertFalse(TranscriptionParking.park(context, modelHeld("a.ogg")))

        logFailing = false
        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `a hold for a missing model is reported as not held when its record cannot be written`() {
        logFailing = true

        assertFalse(TranscriptionHolds.holdForMissingModel(context, held("a.ogg"), TranscriptionRunGate.Kind.AFTER_CALL))

        assertTrue(QueueTestKit.timeline(context).contains("transcription hold not fully recorded"))
    }

    @Test
    fun `the worker keeps a run whose hold could not be written and retries it`() = runBlocking {
        logFailing = true
        val w = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "a.ogg", TranscriptionWorker.KEY_AFTER_CALL to true))
            .build()

        assertEquals(ListenableWorker.Result.retry(), w.doWork())
    }

    @Test
    fun `a call whose hold could not be written is queued as an ordinary run`() = runBlocking {
        logFailing = true

        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "new.ogg")
        TranscriptionScheduler.modelHoldJob?.join()

        assertEquals("the call was lost", 1, QueueTestKit.afterCallInfos(context, "new.ogg").size)
    }

    @Test
    fun `clear reports a failed commit, says so in the always-on log and keeps the record`() {
        TranscriptionParking.park(context, held("a.ogg"))
        disk.failing = true

        val cleared = TranscriptionParking.clear(context, TranscriptionParking.keyOf("a.ogg", true))

        assertFalse(cleared)
        assertEquals("a record the disk still has was dropped from the view", 1, TranscriptionParking.all(context).size)
        assertTrue(QueueTestKit.timeline(context).contains("transcription hold record not removed"))
    }

    @Test
    fun `clear of a model hold whose tombstone cannot be written keeps the record`() {
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        logFailing = true

        assertFalse(TranscriptionParking.clear(context, TranscriptionParking.keyOf("a.ogg", true)))

        logFailing = false
        assertEquals(1, TranscriptionParking.all(context).size)
    }

    @Test
    fun `clearRun reports a failed commit and keeps the record`() {
        TranscriptionParking.park(context, held("a.ogg"))
        disk.failing = true

        assertFalse(TranscriptionParking.clearRun(context, held("a.ogg")))
        assertEquals(1, TranscriptionParking.all(context).size)
    }

    @Test
    fun `the prune does not count a hold it could not remove as dropped`() = runBlocking {
        TranscriptionParking.park(context, modelHeld("gone.ogg"))
        TranscriptionHolds.nowMs = { TranscriptionHolds.PRUNE_MIN_AGE_MS * 2 }
        TranscriptionHolds.existingRecordings = { emptySet() }
        logFailing = true
        try {
            assertEquals(0, TranscriptionHolds.pruneDeletedModelHolds(context))
            logFailing = false
            assertEquals(1, TranscriptionParking.all(context).size)
        } finally {
            TranscriptionHolds.nowMs = { System.currentTimeMillis() }
            TranscriptionHolds.existingRecordings = { null }
        }
    }

    @Test
    fun `a release whose clear failed does not count the run as released`() {
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        logFailing = true
        val ready = TranscriptionHolds.engineReadyNow
        TranscriptionHolds.engineReadyNow = { _, _ -> true }
        try {
            assertEquals(0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
            logFailing = false
            assertEquals("the record is still there to be released again", 1, TranscriptionParking.all(context).size)
        } finally {
            TranscriptionHolds.engineReadyNow = ready
        }
    }
}
