/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.userdata.UserDataCarrier
import io.mockk.coEvery
import io.mockk.mockkObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #431 round 2, M1: a merge whose carry did not run keeps the parts; it never retires data it did not move. */
class MergeCarryFailureTest : MergeHarness() {

    @Test
    fun `when the carry fails the parts are kept and still have their data`() = runBlocking {
        tdb.favouriteDao().add(partA)
        mockkObject(UserDataCarrier)
        coEvery { UserDataCarrier.carry(any(), any(), any(), any(), any()) } returns false

        val outcome = MergeService.merge(context, partA, listOf(partB))

        org.junit.Assert.assertTrue("$outcome", outcome == MergeService.Outcome.Failed(MergeFailure.DETAILS))
        assertNotNull("part A is still listed", dao.findByName(partA))
        assertNotNull("part B is still listed", dao.findByName(partB))
        org.junit.Assert.assertTrue(tdb.favouriteDao().isFavourite(partA))
        assertNotNull(dao.findByName(published.single().name))
    }
}
