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

class MergeServiceSafetyTest : MergeHarness() {

    @Test fun equalSizeMismatch() = runBlocking<Unit> {
        afterPublish = { it.writeBytes(ByteArray(it.length().toInt())) }
        assertEquals(Outcome.Failed(MergeFailure.SAVE_FAILED), MergeService.merge(context, partA, listOf(partB)))
        assertTrue(published.single().exists())
        assertEquals(0, deletes)
        assertNull(dao.findByName(published.single().name))
    }

    @Test fun seedConflict() = runBlocking<Unit> {
        afterPublish = { file -> runBlocking { dao.upsert(dao.findByName(partC)!!.copy(displayName = file.name)) } }
        assertEquals(Outcome.Failed(MergeFailure.CATALOGUE_FAILED), MergeService.merge(context, partA, listOf(partB)))
        val final = published.single()
        assertEquals(dao.findByName(partC)!!.localUri, dao.findByName(final.name)!!.localUri)
        assertTrue(manifests.partsOf(final.name).isEmpty())
        assertTrue(final.exists())
    }

    @Test fun wrongName() = runBlocking<Unit> {
        publishedUri = { file ->
            val other = File(output, "other.m4a")
            check(file.renameTo(other))
            android.net.Uri.fromFile(other)
        }
        assertEquals(Outcome.Failed(MergeFailure.SAVE_FAILED), MergeService.merge(context, partA, listOf(partB)))
        assertEquals(0, deletes)
    }

    @Test fun failedExportKeepsCut() = runBlocking<Unit> {
        beforePublish = { error("offline") }
        assertTrue(MergeService.merge(context, partA, listOf(partB)) is Outcome.Failed)
        val scratch = MergeScratch.list(context).single()
        val dest = File(output, "saved")
        val audio = ByteArray(100) { 7 }
        assertFalse(MergeScratch.export(context, scratch, Uri.fromFile(File(output, "missing/path"))))
        assertArrayEquals(audio, File(scratch.uri.path!!).readBytes())
        val stream = MergeIO.stream
        try {
            MergeIO.stream = { c,uri -> if (uri == Uri.fromFile(dest)) ByteArray(100).inputStream() else stream(c,uri) }
            assertFalse(MergeScratch.export(context,scratch,Uri.fromFile(dest)))
            assertArrayEquals(audio,File(scratch.uri.path!!).readBytes())
        } finally { MergeIO.stream = stream }
        assertTrue(MergeScratch.export(context, scratch, Uri.fromFile(dest)))
        assertArrayEquals(audio, dest.readBytes())
        assertFalse(File(scratch.uri.path!!).exists())
    }

}
