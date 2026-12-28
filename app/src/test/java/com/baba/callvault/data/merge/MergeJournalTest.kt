/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.merge.MergeService.Outcome
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.ui.common.RunStop
import com.baba.callvault.ui.common.UnMergeResume
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MergeJournalTest : MergeHarness() {

    @Test fun inertImport() = runBlocking<Unit> {
        val prefs = AppPreferences(context)
        val key = "keep_originals_after_merge"
        for (value in listOf(false,true)) {
            assertTrue(prefs.applySettings(mapOf(key to value)))
            assertFalse(prefs.rawValues().containsKey(key))
            merge(partA,partB)
            assertNotNull(dao.findByName(partA))
            assertNotNull(dao.findByName(partB))
        }
    }
    @Test fun noJournal() = runBlocking<Unit> {
        var observed = false
        beforePublish = {
            observed = CallBusy.isBusy(partA) && CallBusy.isBusy(it.name) && RunJournal.all(context.filesDir).isEmpty()
        }
        merge(partA, partB)
        assertTrue(observed)
        assertTrue(RunJournal.all(context.filesDir).isEmpty())
    }

    @Test fun unknownFolder() = runBlocking<Unit> {
        every { SafHelper.listFolder(any(), any(), any()) } returns null
        assertEquals(Outcome.Refused(MergeFailure.FOLDER_MISSING), MergeService.merge(context, partA, listOf(partB)))
        assertTrue(published.isEmpty())
    }

    @Test fun failedPublishReleases() = runBlocking<Unit> {
        beforePublish = { error("offline") }
        assertTrue(MergeService.merge(context, partA, listOf(partB)) is Outcome.Failed)
        assertFalse(CallBusy.isBusy(partA))
        assertTrue(MergeGuard.protectedNames.value.isEmpty())
    }

}
