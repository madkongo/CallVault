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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.RetentionPolicy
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

/**
 * G16-C L1 (rv-g16b-r1 L1(b), brief correction 4): a doubted row (one listed GONE in the OLD Drive folder) whose Drive folder then
 * changes is `other_tree`: never listed or opened again, so before this its stamp was never cleared and retention kept its device copy
 * for good. `reconcile` now drops the stale reference and both marks, so the row is judged afresh against the new folder; the presence
 * line counts doubted rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DoubtedRowFolderChangeTest {
    @get:Rule val dbRule = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val call = "20260101_101010.000+0200_in_0501111111.ogg"

    @Test
    fun `a doubted row after a folder change is settled, not kept for good`() = runBlocking<Unit> {
        val dao = RecordingDatabase.get(context).recordingDao()
        dao.upsert(
            RecordingEntry(
                call, localUri = "content://dev/$call", localSizeBytes = 9L, driveUri = "content://drive.test/tree/OLD/document/$call",
                driveSizeBytes = 9L, lastModified = 5L, driveGoneFirstAt = 1_000L, origin = RecordingOrigin.RECORDED,
            ),
        )
        assertEquals("precondition: retention keeps the doubted device copy", false, RetentionPolicy.deviceCopyMayGo(StorageTarget.BOTH, dao.findByName(call)!!))
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/NEW".toUri())

        DriveCatalogRepair.reconcile(context)

        val row = dao.findByName(call)!!
        assertNull("the old folder's reference is dropped", row.driveUri)
        assertNull("the doubt about the old folder is cleared", row.driveGoneFirstAt)
        assertNull(row.driveGoneAt)
        assertEquals("the device copy stays", "content://dev/$call", row.localUri)
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("doubted row(s) settled after a Drive folder change"))
    }

    @Test
    fun `repairFor drops a doubted reference even on an empty listing, and keeps an undoubted one`() {
        val doubted = RecordingEntry(call, localUri = "l", driveUri = "d", driveGoneFirstAt = 1L, origin = RecordingOrigin.RECORDED)
        assertEquals(DriveCatalogRepair.Repair.DROP_REFERENCE, DriveCatalogRepair.repairFor(doubted, emptySet()))
        assertEquals(DriveCatalogRepair.Repair.KEEP, DriveCatalogRepair.repairFor(doubted.copy(driveGoneFirstAt = null), emptySet()))
        assertEquals("Drive-only stays for the presence pass", DriveCatalogRepair.Repair.KEEP, DriveCatalogRepair.repairFor(doubted.copy(localUri = null), emptySet()))
    }
}
