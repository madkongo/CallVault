/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §4.2 (H1), `OriginMergeTest` of §7, through the real catalog writers: an own origin replaces FOUND only with the writer's own
 * publish URI as proof; FOUND never downgrades an own row; a writer reporting a DIFFERENT document keeps the origin and writes the
 * always-on conflict line (no raw name); UNKNOWN becomes own only with proof. The seed and markDrive inserts carry FOUND / DRIVE_SEEN.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OriginMergeTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val wm = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "2026-11-28_10-00-00_out_123.ogg"
    private val ours = "content://dev/document/$name".toUri()
    private val other = "content://dev/document/other-$name".toUri()

    private suspend fun origin(n: String = name) = RecordingDatabase.get(context).recordingDao().findByName(n)!!.origin

    @Test
    fun `FOUND then RECORDED with the proven URI becomes own`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.FOUND)
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.RECORDED)
        assertEquals(RecordingOrigin.RECORDED, origin())
    }

    @Test
    fun `RECORDED then FOUND stays own`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.RECORDED)
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.FOUND)
        assertEquals(RecordingOrigin.RECORDED, origin())
    }

    @Test
    fun `an own writer whose URI is not the row's document keeps the origin and logs a conflict without the name`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, other, 10L, 1L, RecordingOrigin.FOUND)
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.RECORDED)
        assertEquals(RecordingOrigin.FOUND, origin())
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("catalog: origin conflict"))
        assertFalse("the always-on line holds no raw name", log.contains(name))
    }

    @Test
    fun `UNKNOWN becomes own only with proof, and replaces FOUND but nothing else`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.FOUND)
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.UNKNOWN)
        assertEquals(RecordingOrigin.UNKNOWN, origin())
        RecordingCatalog.recordLocal(context, name, other, 10L, 1L, RecordingOrigin.MERGED)
        assertEquals("a different document is no proof", RecordingOrigin.UNKNOWN, origin())
        RecordingCatalog.recordLocal(context, name, other, 10L, 1L, RecordingOrigin.MERGED)
        // The first MERGED write moved the device copy to `other`; the second write is proven by that very URI.
        assertEquals(RecordingOrigin.MERGED, origin())
        RecordingCatalog.recordLocal(context, name, other, 10L, 1L, RecordingOrigin.UNKNOWN)
        assertEquals("UNKNOWN never replaces an own origin", RecordingOrigin.MERGED, origin())
    }

    @Test
    fun `a markDrive insert is DRIVE_SEEN and never changes an existing origin`() = runBlocking {
        RecordingCatalog.markDrive(context, "drive-only.ogg", "content://drive/document/x".toUri(), 5L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        assertEquals(RecordingOrigin.DRIVE_SEEN, origin("drive-only.ogg"))
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, name, "content://drive/document/y".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        assertEquals(RecordingOrigin.RECORDED, origin())
    }

    @Test
    fun `a renamed row keeps its origin`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.FOUND)
        RecordingCatalog.renameLocal(context, name, "renamed.ogg", "content://dev/document/renamed.ogg".toUri(), 10L, 1L, renameDrive = { _, _, _, _ -> null })
        assertEquals(RecordingOrigin.FOUND, origin("renamed.ogg"))
    }

    @Test
    fun `the seed inserts device rows as FOUND and Drive-only rows as DRIVE_SEEN, and keeps an existing row's origin`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, ours, 10L, 1L, RecordingOrigin.RECORDED)
        val item = { n: String, u: String ->
            RecordingsRepository.RecordingItem(u.toUri(), n, 10L, 1L, direction = null, displayDate = null, startedAtMillis = null, number = null)
        }
        val device = RecordingsRepository.seedPlan(
            com.baba.callvault.data.StorageTarget.BOTH, "content://dev/tree/a".toUri(), null, driveAllowed = false,
        ) { listOf(item(name, ours.toString()), item("found.ogg", "content://dev/document/found.ogg")) }
        val drive = RecordingsRepository.seedPlan(
            com.baba.callvault.data.StorageTarget.DRIVE, null, "content://drive/tree/a".toUri(), driveAllowed = true,
        ) { listOf(item("seen.ogg", "content://drive/document/seen.ogg")) }
        RecordingCatalog.seedBatch(context, device.rows + drive.rows)
        assertEquals(RecordingOrigin.RECORDED, origin())
        assertEquals(RecordingOrigin.FOUND, origin("found.ogg"))
        assertEquals(RecordingOrigin.DRIVE_SEEN, origin("seen.ogg"))
    }

    @Test
    fun `the merge rule table`() {
        val m = RecordingOrigin.Companion
        assertEquals(RecordingOrigin.RECORDED to RecordingOrigin.MergeOutcome.SET, m.merge(null, null, RecordingOrigin.RECORDED, null))
        assertEquals(RecordingOrigin.LEGACY, m.merge(RecordingOrigin.LEGACY, "a", RecordingOrigin.FOUND, null).first)
        assertEquals(RecordingOrigin.REPAIRED, m.merge(RecordingOrigin.LEGACY, null, RecordingOrigin.REPAIRED, "a").first)
        assertEquals(RecordingOrigin.MergeOutcome.CONFLICT, m.merge(RecordingOrigin.DRIVE_SEEN, "b", RecordingOrigin.RESCUED, "a").second)
        assertEquals(RecordingOrigin.DRIVE_SEEN, m.merge(RecordingOrigin.DRIVE_SEEN, null, RecordingOrigin.UNKNOWN, null).first)
        assertEquals(RecordingOrigin.WAITING, m.merge(RecordingOrigin.WAITING, null, RecordingOrigin.LEGACY, null).first)
        assertEquals(RecordingOrigin.UNKNOWN, RecordingOrigin.fromStored("SOMETHING_NEWER"))
        assertEquals(RecordingOrigin.UNKNOWN, RecordingOrigin.fromStored(null))
        val e = RecordingEntry("x", origin = RecordingOrigin.IMPORTED)
        assertEquals(RecordingOrigin.IMPORTED, e.copy(localUri = "u").origin)
    }
}
