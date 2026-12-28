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

class MergeRetireFreshStampsTest : MergeHarness() {

    @Test fun lateStamp() = runBlocking<Unit> {
        beforePublish = { runBlocking { dao.setDrive(partA, "content://drive/a", 50) } }
        merge(partA, partB)
        assertEquals("content://drive/a", dao.findByName(partA)?.driveUri)
        assertEquals(0, deletes)
    }

    @Test fun refusalNeverNeeded() = runBlocking<Unit> {
        merge(partA, partB)
        assertEquals(0, deletes)
        assertTrue(File(context.filesDir, partA).exists())
    }

    @Test fun driveDoesNotRoute() = runBlocking<Unit> {
        AppPreferences(context).setStorageTarget(StorageTarget.DRIVE)
        var cancelled = 0
        val old = RunRoute.cancelCopy
        try {
            RunRoute.cancelCopy = { _, _ -> cancelled++ }
            merge(partA, partB)
            verify(exactly = 0) { StorageRouter.routeCopy(any(), any(), any(), any(),false,true) }
            assertEquals(0, cancelled)
        } finally { RunRoute.cancelCopy = old }
    }

    @Test fun bothRoutesOutputFirst() = runBlocking<Unit> {
        AppPreferences(context).setStorageTarget(StorageTarget.BOTH)
        val calls = mutableListOf<String>()
        every { StorageRouter.routeCopy(any(), any(), any(), any(),false,true) } answers { calls.add(thirdArg()); true }
        val j = merge(partA, partB)
        assertEquals(j, calls.first())
        assertTrue(calls.containsAll(listOf(partA, partB)))
    }

}
