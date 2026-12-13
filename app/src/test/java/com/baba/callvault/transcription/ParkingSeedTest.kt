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
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.RefusingCommitPrefs
import java.io.IOException
import java.io.Reader
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design L3, §6 T23): a phone that ran a branch build holds records stamped with the wall clock. The first sequence of
 * this build is seeded above every stamp it can read, so a newer record is never read as the older one; with only part of the model hold
 * log readable, no seed is made and no record is written (told).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ParkingSeedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "x.ogg"
    private val key = TranscriptionParking.keyOf(name, true)

    private fun prefs(file: String) = context.getSharedPreferences(file, Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        prefs("cv_transcription_parked").edit().clear().commit()
        prefs("cv_transcription_parked_seq").edit().clear().commit()
        ModelHoldLog.resetForTest(context)
        TranscriptionParking.wallClock = { 1_000L }
    }

    @After
    fun tearDown() {
        TranscriptionParking.prefsFor = { c -> c.applicationContext.getSharedPreferences("cv_transcription_parked", Context.MODE_PRIVATE) }
        TranscriptionParking.resetForTest()
        ModelHoldLog.resetForTest(context)
    }

    private fun held(reason: TranscriptionParking.HoldReason) =
        TranscriptionParking.Parked(displayName = name, language = null, userRequested = false, service = null, afterCall = true, holdReason = reason)

    @Test
    fun `T23 a hold written after a branch build's wall-clock record is read as the newer one`() {
        // The branch build's CALL hold, stamped with the wall clock, in the preferences file.
        val old = JSONObject().put("name", name).put("afterCall", true).put("holdReason", "CALL").put("writtenAt", 1_700_000_000_000L)
        prefs("cv_transcription_parked").edit().putString(key, old.toString()).commit()
        // The old record cannot be removed when the run moves to the model log: both records stay, and the stamps decide.
        val real = prefs("cv_transcription_parked")
        TranscriptionParking.prefsFor = { RefusingCommitPrefs(real) }

        assertTrue(TranscriptionParking.park(context, held(TranscriptionParking.HoldReason.MODEL)))

        assertEquals(listOf(TranscriptionParking.HoldReason.MODEL), TranscriptionParking.all(context).map { it.holdReason })
    }

    @Test
    fun `T23b with the model hold log read only in part, no sequence is seeded and the hold is not written`() {
        ModelHoldLog.fileFor(context).writeText(JSONObject().put("key", "n:y.ogg").put("writtenAt", 1L).toString() + "\n")
        ModelHoldLog.resetForTest()
        ModelHoldLog.readerFor = { _ ->
            object : Reader() {
                override fun read(cbuf: CharArray, off: Int, len: Int): Int = throw IOException("disk read failed")
                override fun close() = Unit
            }
        }

        assertFalse(TranscriptionParking.park(context, held(TranscriptionParking.HoldReason.CALL)))

        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("transcription hold record not written"))
        assertFalse("a sequence was seeded from part of the log", prefs("cv_transcription_parked_seq").contains("seq"))
    }
}
