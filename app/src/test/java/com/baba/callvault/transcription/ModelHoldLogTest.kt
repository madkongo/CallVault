/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 M4: the runs held for a missing model are kept in an append-only log, so holding one more call costs one appended line
 * and not a rewrite of every call already held; nothing is lost across a restart, a torn line or a compaction, and a record in the old
 * place (the preferences file of the build before) is still read and released.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelHoldLogTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val defaultReady = TranscriptionHolds.engineReadyNow
    private val logFile get() = ModelHoldLog.fileFor(context)
    private val prefsFile get() = context.getSharedPreferences("cv_transcription_parked", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        script.next = { Outcome.SUCCESS }
        QueueTestKit.startWorkManager(workManagerRule, script)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    private fun held(name: String) = TranscriptionParking.Parked(name, null, false, null, afterCall = true, holdReason = HoldReason.MODEL, heldAtMs = 5L)

    /** What a new process sees: the cache is dropped, the file stays. */
    private fun restart() = ModelHoldLog.fileFor.let { keep -> ModelHoldLog.resetForTest(); ModelHoldLog.fileFor = keep }

    @Test
    fun `a hold is one appended line, the preferences file stays empty, and every call reads back`() {
        repeat(400) { assertTrue(TranscriptionParking.park(context, held("c$it.ogg"))) }

        assertEquals("the preferences file grew with the held calls", 0, prefsFile.all.size)
        assertEquals(400, TranscriptionParking.all(context).size)
        val (lines, live) = ModelHoldLog.sizeForTest(context)
        assertEquals(400, live)
        assertEquals("a hold is one line", 400, lines)
    }

    @Test
    fun `the cost of one more hold does not grow with the calls already held`() {
        repeat(300) { TranscriptionParking.park(context, held("c$it.ogg")) }
        val before = logFile.length()

        TranscriptionParking.park(context, held("one-more.ogg"))

        val grew = logFile.length() - before
        assertTrue("one hold wrote $grew bytes into a log of $before", grew in 1..600)
    }

    @Test
    fun `every held call survives a restart, a release survives it too`() {
        repeat(50) { TranscriptionParking.park(context, held("c$it.ogg")) }
        TranscriptionParking.clear(context, TranscriptionParking.keyOf("c7.ogg", true))

        restart()

        val names = TranscriptionParking.all(context).mapNotNull { it.displayName }.toSet()
        assertEquals(49, names.size)
        assertTrue("c7.ogg" !in names)
        assertEquals(HoldReason.MODEL, TranscriptionParking.all(context).first().holdReason)
    }

    @Test
    fun `holds and releases in a long run keep the log bounded, and lose none`() {
        repeat(2_000) { i ->
            TranscriptionParking.park(context, held("c$i.ogg"))
            if (i >= 10) TranscriptionParking.clear(context, TranscriptionParking.keyOf("c${i - 10}.ogg", true))
        }

        val (lines, live) = ModelHoldLog.sizeForTest(context)
        assertEquals(10, live)
        assertTrue("the log was never compacted: $lines lines for $live records", lines <= 200)
        restart()
        assertEquals((1_990..1_999).map { "c$it.ogg" }.toSet(), TranscriptionParking.all(context).mapNotNull { it.displayName }.toSet())
    }

    @Test
    fun `a torn last line is skipped, and the next hold is not joined to it`() {
        TranscriptionParking.park(context, held("a.ogg"))
        logFile.appendText("\n{\"key\":\"a:torn.ogg\",\"name\":\"tor")
        restart()

        assertEquals(listOf("a.ogg"), TranscriptionParking.all(context).mapNotNull { it.displayName })
        assertTrue(TranscriptionParking.park(context, held("b.ogg")))
        restart()

        assertEquals(setOf("a.ogg", "b.ogg"), TranscriptionParking.all(context).mapNotNull { it.displayName }.toSet())
    }

    @Test
    fun `asking again for the same call replaces its hold, never adds a second`() {
        TranscriptionParking.park(context, held("a.ogg"))
        TranscriptionParking.park(context, held("a.ogg").copy(heldAtMs = 99L))

        val all = TranscriptionParking.all(context)
        assertEquals(1, all.size)
        assertEquals(99L, all.single().heldAtMs)
    }

    @Test
    fun `a record the build before wrote to the preferences file is still read, released and removed there`() = runBlocking {
        prefsFile.edit().putString(
            "a:old.ogg",
            """{"name":"old.ogg","language":null,"user":false,"service":null,"afterCall":true,"holdReason":"MODEL","heldAtMs":1}""",
        ).commit()
        TranscriptionParking.park(context, held("new.ogg"))
        assertEquals(setOf("old.ogg", "new.ogg"), TranscriptionParking.all(context).mapNotNull { it.displayName }.toSet())
        TranscriptionHolds.engineReadyNow = { _, _ -> true }
        try {
            assertEquals(2, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        } finally {
            TranscriptionHolds.engineReadyNow = defaultReady
        }

        assertTrue(TranscriptionParking.all(context).isEmpty())
        assertEquals("the old record was left in the preferences file", 0, prefsFile.all.size)
        assertEquals(1, QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + "a:old.ogg").size)
    }

    @Test
    fun `a held run written again by this build moves out of the old place, not into both`() {
        prefsFile.edit().putString(
            "a:x.ogg",
            """{"name":"x.ogg","language":null,"user":false,"service":null,"afterCall":true,"holdReason":"MODEL","heldAtMs":1}""",
        ).commit()

        TranscriptionParking.park(context, held("x.ogg"))

        assertEquals(1, TranscriptionParking.all(context).size)
        assertEquals(0, prefsFile.all.size)
    }

    @Test
    fun `a hold that changes reason leaves the log`() {
        TranscriptionParking.park(context, held("a.ogg"))

        TranscriptionParking.park(context, held("a.ogg").copy(holdReason = HoldReason.CALL))

        assertEquals(HoldReason.CALL, TranscriptionParking.all(context).single().holdReason)
        assertEquals(0, ModelHoldLog.sizeForTest(context).second)
    }
}
