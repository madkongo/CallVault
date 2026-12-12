/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review C50: the catalog is stamped before the device copy is deleted and cleared after, never before. */
class StampAndDeleteTest {
    private val events = ArrayList<String>()

    private fun run(isSidecar: Boolean = false, mayDelete: Boolean = true, deleteResult: Boolean = true): Boolean = runBlocking {
        CloudCopyPolicy.stampAndDelete(
            isSidecar = isSidecar,
            mayDelete = mayDelete,
            stamp = { clear -> events += "stamp(clearLocal=$clear)" },
            delete = { events += "delete"; deleteResult },
        )
    }

    @Test
    fun `stamps the Drive copy first, deletes, then clears the local link`() {
        assertTrue(run())
        assertEquals(listOf("stamp(clearLocal=false)", "delete", "stamp(clearLocal=true)"), events)
    }

    @Test
    fun `a refused delete keeps the local link`() {
        assertFalse(run(deleteResult = false))
        assertEquals(listOf("stamp(clearLocal=false)", "delete", "stamp(clearLocal=false)"), events)
    }

    @Test
    fun `an unverified copy is stamped once and never deleted`() {
        assertFalse(run(mayDelete = false))
        assertEquals(listOf("stamp(clearLocal=false)"), events)
    }

    @Test
    fun `a sidecar is deleted when allowed but never stamped`() {
        assertTrue(run(isSidecar = true))
        assertEquals(listOf("delete"), events)
    }
}
