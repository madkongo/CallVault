/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CallFamily
import com.baba.callvault.data.transcripts.CallFamilyMarks
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baba.callvault.testing.IsolatedDbRule

/**
 * BabApps #560 D3b (T13, T17): a template-named app call whose mark is gone (data cleared, another phone) shows as a phone call,
 * but the two readers that learn or persist from a phone call refuse it: its call family is UNKNOWN (neutral sides, a Swap stores
 * nothing: HomeScreen's onChooseSpeakerMap returns on UNKNOWN), and it never takes a phone call's call-log length.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppLabelWithoutMarkTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stamp = "20261126_194804.850+0200"
    private val markless = "${stamp}_WhatsApp_Dana.ogg"
    private val phoneCall = "${stamp}_in_Phone_Dana.ogg"

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit().clear().commit()
        AppCallNames.resetForTest(app)
        CallFamily.resetForTest()
        CallFamilyMarks.clearForTest(app)
        AppPreferences(app).setWriteMetadataFileEnabled(false)
    }

    @After
    fun tearDown() {
        AppCallNames.resetForTest(null)
        CallFamily.resetForTest()
    }

    @Test
    fun `T13 a markless name with an app's word has no call family, a phone call keeps CARRIER`() = runBlocking {
        assertEquals(CallFamily.Family.UNKNOWN, CallFamily.of(app, markless))
        assertEquals(CallFamily.Family.CARRIER, CallFamily.of(app, phoneCall))
        // Its own app-call mark makes it APP, as before.
        AppCallNames.record(markless, "WhatsApp", "{date}_{source}_{contact_name}")
        assertEquals(CallFamily.Family.APP, CallFamily.of(app, markless))
    }

    @Test
    fun `T17 a markless name with an app's word never takes the call log's length, a phone call does`() {
        val start = RecordingsRepository.parseName(markless).startedAtMillis!!
        val log = mapOf(start to CallDurationLookup.CallMatch(durationSeconds = 95L, isIncoming = true))
        assertNull(CallLogLength.forRow(markless, start, log, emptySet()))
        assertEquals(95L, CallLogLength.forRow(phoneCall, start, log, emptySet()))
        val rows = listOf(
            RecordingEntry(markless, localUri = "content://x/a", origin = RecordingOrigin.RECORDED),
            RecordingEntry(phoneCall, localUri = "content://x/b", origin = RecordingOrigin.RECORDED),
        )
        val probed = DurationBackfill.rowsToFill(rows) { CallLogLength.forRow(it.displayName, start, log, emptySet()) }
        assertEquals("only the markless one reads its own audio length", listOf(markless), probed.map { it.displayName })
    }
}
