/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G16 §5.2 (M7), "the fixer confirms with a test": the merge's Drive download stays in `cacheDir/merge-temp`, which the call-start
 * `allocateBytes` may clear. A download that vanishes before the join is a failed merge with its message, and nothing of the user's
 * is touched. Through the real [MergeService.merge] over the real catalog ([MergeHarness]); the vanish happens at the phase change.
 */
class MergeTempVanishTest : MergeHarness() {

    @Test
    fun `a Drive download cleared from the cache before the join is a failed merge with its message`(): Unit = runBlocking {
        // partB is Drive-only: its only copy is a "Drive" document the merge downloads into merge-temp first.
        val drive = File(context.filesDir, "drive-$partB").apply { writeBytes(ByteArray(50)) }
        val row = dao.findByName(partB)!!
        dao.upsert(row.copy(localUri = null, driveUri = Uri.fromFile(drive).toString(), driveSizeBytes = 50L))

        val outcome = MergeService.merge(context, partA, listOf(partB), onPhase = { phase ->
            if (phase == MergePhase.MERGING) File(context.cacheDir, "merge-temp").deleteRecursively()
        })

        assertTrue("$outcome", outcome is MergeService.Outcome.Failed)
        assertEquals(MergeFailure.JOIN_FAILED, (outcome as MergeService.Outcome.Failed).failure)
        assertTrue("the failure carries its message", outcome.reason.isNotBlank())
        assertNotNull("the device original is untouched", dao.findByName(partA)?.localUri)
        assertTrue(drive.exists())
        assertEquals("no merged row was made", setOf(partA, partB, partC), dao.getAll().map { it.displayName }.toSet())
    }
}
