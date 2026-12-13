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
import androidx.work.WorkInfo
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
import com.baba.callvault.transcription.cloud.CloudKeyStore
import com.baba.callvault.transcription.cloud.TranscriptionService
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
 * BabApps #576 round 4: the release never throws (a refused re-hold of one record ends nothing for the others), a rename writes before
 * it clears, a release asks the engine once per service, a clear that failed does not make the next release restart the run it queued,
 * and a hold that moved out of the model log reports success once its new record is on disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HoldReleaseRoundFourTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val realPrefs = TranscriptionParking.prefsFor
    private val defaultReady = TranscriptionHolds.engineReadyNow
    private val defaultYields = TranscriptionHolds.yieldsNow
    private val defaultEnqueue = TranscriptionHolds.heldCheckEnqueue
    private val blocker: java.io.File = java.io.File.createTempFile("cv-blocker", ".tmp")

    /** A store whose disk refuses: every commit ([failAll]) or only a commit that writes a record ([failPuts]). */
    private class FlakyDisk(private val real: SharedPreferences) : SharedPreferences by real {
        var failAll = false
        var failPuts = false
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
            private val inner = real.edit()
            private var puts = false
            override fun putString(key: String, value: String?) = apply { puts = true; inner.putString(key, value) }
            override fun remove(key: String) = apply { inner.remove(key) }
            override fun commit(): Boolean { inner.apply(); return !(failAll || (failPuts && puts)) }
            override fun apply() = inner.apply()
        }
    }

    private lateinit var disk: FlakyDisk
    private var logFailing = false

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        script.next = { Outcome.SUCCESS }
        QueueTestKit.startWorkManager(workManagerRule, script)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        disk = FlakyDisk(realPrefs(context))
        TranscriptionParking.prefsFor = { disk }
        val real = ModelHoldLog.fileFor
        ModelHoldLog.fileFor = { c -> if (logFailing) java.io.File(blocker, "log") else real(c) }
    }

    @After
    fun tearDown() {
        TranscriptionHolds.engineReadyNow = defaultReady
        TranscriptionHolds.yieldsNow = defaultYields
        TranscriptionHolds.heldCheckEnqueue = defaultEnqueue
        TranscriptionEngineChoice.resetKeyCheckForTest()
        TranscriptionParking.prefsFor = realPrefs
        realPrefs(context).edit().clear().commit()
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ModelHoldLog.resetForTest(context)
        blocker.delete()
        QueueTestKit.reset(context)
    }

    private fun held(name: String, afterCall: Boolean = true) = TranscriptionParking.Parked(name, null, false, null, afterCall = afterCall)

    private fun callHeld(name: String, afterCall: Boolean = true) = held(name, afterCall).copy(holdReason = HoldReason.CALL, heldAtMs = 1L)

    private fun modelHeld(name: String) = held(name).copy(holdReason = HoldReason.MODEL, heldAtMs = 1L)

    // ---- 1: release never throws

    @Test
    fun `a release whose re-hold of one record is refused does not throw, keeps that record, tells it and still releases the others`() {
        TranscriptionParking.park(context, callHeld("a.ogg"))
        TranscriptionParking.park(context, modelHeld("b.ogg"))
        TranscriptionHolds.yieldsNow = { _, _ -> YieldReason.HOT }
        TranscriptionHolds.engineReadyNow = { _, _ -> true }
        disk.failAll = true

        val released = TranscriptionHolds.release(context, TranscriptionHolds.Trigger.APP_START)

        assertEquals("the record after the refused one was not released", 1, released)
        disk.failAll = false
        val left = TranscriptionParking.all(context)
        assertEquals(listOf("a.ogg"), left.mapNotNull { it.displayName })
        assertEquals("the old record was not kept as it was", HoldReason.CALL, left.single().holdReason)
        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("held run check failed"))
    }

    @Test
    fun `the held check keeps its 15 minute chain when a re-hold was refused`() {
        TranscriptionParking.park(context, callHeld("a.ogg"))
        TranscriptionHolds.yieldsNow = { _, _ -> YieldReason.HOT }
        var queued = 0
        TranscriptionHolds.heldCheckEnqueue = { _, _ -> queued++ }
        disk.failAll = true

        assertTrue(TranscriptionHolds.check(context))

        assertEquals("the chain was cut", 1, queued)
    }

    @Test
    fun `a release whose readiness check throws does not throw and releases the others`() {
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        TranscriptionParking.park(context, modelHeld("b.ogg"))
        var asked = 0
        TranscriptionHolds.engineReadyNow = { _, record -> if (asked++ == 0) error("keystore") else record.displayName != null }

        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.APP_START)

        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("held run check failed"))
    }

    // ---- 2: a rename writes before it clears

    @Test
    fun `a rename whose new record is refused keeps the old record, and the loop goes on to the next`() {
        TranscriptionParking.park(context, callHeld("A.ogg", afterCall = false))
        TranscriptionParking.park(context, modelHeld("A.ogg"))
        disk.failPuts = true

        TranscriptionScheduler.renameParked(context, "A.ogg", "B.ogg")

        disk.failPuts = false
        val byKey = TranscriptionParking.all(context).associateBy { it.key }
        assertTrue("the held run was lost with its refused write", "n:A.ogg" in byKey)
        assertEquals(HoldReason.CALL, byKey.getValue("n:A.ogg").holdReason)
        assertTrue("the loop stopped at the refused record", "a:B.ogg" in byKey)
        assertFalse("a:A.ogg" in byKey)
        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("renamed recording's held run not moved"))
    }

    @Test
    fun `a rename of a run held for mobile data keeps the old record when the new one is refused`() {
        TranscriptionParking.park(context, held("A.ogg", afterCall = false))
        disk.failPuts = true

        TranscriptionScheduler.renameParked(context, "A.ogg", "B.ogg")

        disk.failPuts = false
        assertEquals(listOf("A.ogg"), TranscriptionParking.all(context).mapNotNull { it.displayName })
    }

    // ---- 4: readiness is asked once per service

    @Test
    fun `a release asks whether the cloud key decrypts once, however many calls are held`() {
        val prefs = AppPreferences(context)
        prefs.setTranscriptionService(TranscriptionService.GROQ)
        prefs.recordCloudConsent(TranscriptionService.GROQ)
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().putString("key_groq", "sealed").commit()
        var decrypts = 0
        TranscriptionEngineChoice.keyReadable = { _, _ -> decrypts++; true }
        (1..6).forEach { TranscriptionParking.park(context, modelHeld("c$it.ogg")) }

        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)

        assertEquals("one Keystore decrypt per held call", 1, decrypts)
    }

    // ---- 5: a failed clear does not restart the run it queued

    @Test
    fun `a record that could not be cleared is queued again with KEEP, so a running run is not restarted`() {
        // Waiting for a charger, so the queued run stays ENQUEUED in the test WorkManager (it would otherwise run at once).
        AppPreferences(context).setTranscriptionRequiresCharging(true)
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        TranscriptionHolds.engineReadyNow = { _, _ -> true }
        val unique = TranscriptionScheduler.PARKED_WORK_PREFIX + "a:a.ogg"
        logFailing = true

        assertEquals(0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        val first = QueueTestKit.infos(context, unique).single()
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        assertEquals(0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))

        val second = QueueTestKit.infos(context, unique)
        assertTrue("the second release replaced the run queued by the first: ${second.map { it.id to it.state }}", second.any { it.id == first.id && it.state == WorkInfo.State.ENQUEUED })
        assertTrue(second.none { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun `once the clear works again, the next release removes the record`() {
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        TranscriptionHolds.engineReadyNow = { _, _ -> true }
        logFailing = true
        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)
        logFailing = false

        assertEquals(1, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))

        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    // ---- 8 (LOW-9): the tombstone that failed is retried, and the newer record wins

    @Test
    fun `a hold that moved out of the model log reports success when its record is on disk, although the tombstone failed`() {
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        logFailing = true

        val written = TranscriptionParking.park(context, modelHeld("a.ogg").copy(holdReason = HoldReason.CALL, heldAtMs = 2L))

        assertTrue("a record that is on disk was reported as not written", written)
        val seen = TranscriptionParking.all(context).single()
        assertEquals("the older model record won", HoldReason.CALL, seen.holdReason)
    }

    @Test
    fun `the tombstone that failed is written later, and the old model record is gone`() {
        TranscriptionParking.park(context, modelHeld("a.ogg"))
        logFailing = true
        TranscriptionParking.park(context, modelHeld("a.ogg").copy(holdReason = HoldReason.CALL, heldAtMs = 2L))
        logFailing = false

        TranscriptionParking.all(context)

        assertFalse("the tombstone was never retried", ModelHoldLog.contains(context, "a:a.ogg"))
        assertEquals(HoldReason.CALL, TranscriptionParking.all(context).single().holdReason)
    }

    @Test
    fun `a model hold written after an older preferences record of the same call is the one that is read`() {
        TranscriptionParking.park(context, callHeld("a.ogg"))
        // The removal of the older record from the preferences file is refused.
        disk.failAll = true

        assertTrue(TranscriptionParking.park(context, modelHeld("a.ogg").copy(heldAtMs = 3L)))

        disk.failAll = false
        assertEquals(HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
    }
}
