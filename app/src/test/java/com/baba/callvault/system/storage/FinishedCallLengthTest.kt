/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.system.storage

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** BabApps #530: a finished call stores the length of its own audio; the list shows it, not the call log's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FinishedCallLengthTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private val uri = Uri.parse("content://x/tree/doc/finished.ogg")
    private fun stored(name: String) = runBlocking { RecordingDatabase.get(context).recordingDao().findByName(name)?.durationSeconds }

    @Test
    fun `a call that stopped early stores 5 s and the list shows 5 not the call log's 42`() = runBlocking {
        RecordingCatalog.recordLocal(context, "a530.ogg", uri, 100L, 1L, origin = RecordingOrigin.RECORDED)
        FinishedCallLength.store(context, "a530.ogg", uri) { _, _ -> 5_000L }
        val storedSeconds = stored("a530.ogg")
        assertEquals(5L, storedSeconds)
        assertEquals(5L, RecordingsRepository.preferredKnownSeconds(fromCallLog = 42L, stored = storedSeconds))
    }

    @Test
    fun `an old row with no stored length still uses the call log`() {
        assertEquals(42L, RecordingsRepository.preferredKnownSeconds(fromCallLog = 42L, stored = null))
        assertNull(RecordingsRepository.preferredKnownSeconds(fromCallLog = null, stored = null))
    }

    @Test
    fun `an unreadable or empty file stores nothing and does not throw`() = runBlocking {
        RecordingCatalog.recordLocal(context, "b530.ogg", uri, 100L, 1L, origin = RecordingOrigin.RECORDED)
        FinishedCallLength.store(context, "b530.ogg", uri) { _, _ -> 0L }
        FinishedCallLength.store(context, "b530.ogg", uri) { _, _ -> error("provider gone") }
        assertNull(stored("b530.ogg"))
    }

    // Every finish path that writes a RECORDED catalog row also asks for the length, after the row exists.
    private fun src(path: String) = File("src/main/java/com/baba/callvault/$path").readText()

    @Test
    fun `the carrier finish path stores the length after the catalog write`() {
        val s = src("services/recording/RecordingForegroundService.kt")
        assertTrue(s.indexOf("FinishedCallLength.waveformAndLength(") > s.indexOf("RecordingCatalog.recordLocalReporting("))
        assertTrue(s.contains("FinishedCallLength.waveformAndLength("))
    }

    @Test
    fun `the app call finish path stores the length after the catalog write`() {
        val s = src("services/recording/VoipRecordingCoordinator.kt")
        assertTrue(s.contains("FinishedCallLength.waveformAndLength("))
        assertTrue(s.indexOf("FinishedCallLength.waveformAndLength(") > s.indexOf("RecordingCatalog.recordLocalReporting("))
    }
}
