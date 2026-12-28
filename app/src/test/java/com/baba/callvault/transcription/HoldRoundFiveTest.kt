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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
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
 * BabApps #576 round 5: which of two records of one held run is newer is decided by a persisted sequence (never the wall clock, never a
 * per-process counter), a sequence that cannot be kept writes no record, and a rename to the same name or with a refused clear never loses
 * or hides a hold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HoldRoundFiveTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val realPrefs = TranscriptionParking.prefsFor
    private val realSeqPrefs = TranscriptionParking.seqPrefsFor
    private val blocker: java.io.File = java.io.File.createTempFile("cv-blocker", ".tmp")
    private var logFailing = false

    /** A store whose disk refuses: a commit that removes a record ([failRemoves]) or one that writes a long ([failLongs]). */
    private class FlakyDisk(private val real: SharedPreferences) : SharedPreferences by real {
        var failRemoves = false
        var failLongs = false
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
            private val inner = real.edit()
            private var removes = false
            private var longs = false
            override fun putString(key: String, value: String?) = apply { inner.putString(key, value) }
            override fun putLong(key: String, value: Long) = apply { longs = true; inner.putLong(key, value) }
            override fun remove(key: String) = apply { removes = true; inner.remove(key) }
            override fun commit(): Boolean { inner.apply(); return !((failRemoves && removes) || (failLongs && longs)) }
            override fun apply() = inner.apply()
        }
    }

    private lateinit var disk: FlakyDisk
    private lateinit var seqDisk: FlakyDisk

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        script.next = { Outcome.SUCCESS }
        QueueTestKit.startWorkManager(workManagerRule, script)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        disk = FlakyDisk(realPrefs(context))
        TranscriptionParking.prefsFor = { disk }
        seqDisk = FlakyDisk(realSeqPrefs(context))
        TranscriptionParking.seqPrefsFor = { seqDisk }
        val real = ModelHoldLog.fileFor
        ModelHoldLog.fileFor = { c -> if (logFailing) java.io.File(blocker, "log") else real(c) }
    }

    @After
    fun tearDown() {
        TranscriptionParking.prefsFor = realPrefs
        TranscriptionParking.seqPrefsFor = realSeqPrefs
        realPrefs(context).edit().clear().commit()
        ModelHoldLog.resetForTest(context)
        TranscriptionParking.resetForTest()
        blocker.delete()
        QueueTestKit.reset(context)
    }

    private fun held(name: String) = TranscriptionParking.Parked(name, null, false, null, afterCall = true)
    private fun callHeld(name: String) = held(name).copy(holdReason = HoldReason.CALL, heldAtMs = 1L)
    private fun modelHeld(name: String) = held(name).copy(holdReason = HoldReason.MODEL, heldAtMs = 1L)

    @Test
    fun a_record_written_in_a_later_process_is_read_as_the_newer_one() {
        (1..3).forEach { assertTrue(TranscriptionParking.park(context, callHeld("other$it.ogg"))) }
        assertTrue(TranscriptionParking.park(context, modelHeld("A.ogg")))
        // A new process: nothing kept in memory. The model log's old line cannot be removed there, so both records stay.
        TranscriptionParking.resetForTest()
        logFailing = true

        assertTrue(TranscriptionParking.park(context, callHeld("A.ogg")))

        val a = TranscriptionParking.all(context).filter { it.displayName == "A.ogg" }
        assertEquals("the older record was read as the newer one: $a", listOf(HoldReason.CALL), a.map { it.holdReason })
    }

    @Test
    fun a_write_sequence_that_cannot_be_kept_writes_no_record_and_says_so() {
        seqDisk.failLongs = true

        assertFalse(TranscriptionParking.park(context, callHeld("A.ogg")))

        assertTrue(TranscriptionParking.all(context).isEmpty())
        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("transcription hold record not written"))
    }

    @Test
    fun a_rename_to_the_same_name_keeps_the_hold() {
        assertTrue(TranscriptionParking.park(context, callHeld("A.ogg")))

        TranscriptionScheduler.renameParked(context, "A.ogg", "A.ogg")

        assertEquals(listOf("A.ogg"), TranscriptionParking.all(context).mapNotNull { it.displayName })
    }

    @Test
    fun a_rename_whose_old_record_cannot_be_cleared_is_told_as_not_moved() {
        assertTrue(TranscriptionParking.park(context, callHeld("A.ogg")))
        disk.failRemoves = true

        TranscriptionScheduler.renameParked(context, "A.ogg", "B.ogg")

        assertTrue("the new record was not written", TranscriptionParking.all(context).any { it.displayName == "B.ogg" })
        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("renamed recording's held run not moved"))
    }
}
