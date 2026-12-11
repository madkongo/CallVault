/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.system.storage.G16dSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 2 (Kotlin LOW): two overlapping usage reads that finish out of order show the newer one, never the older. */
class LatestOnlyTest {

    @Test
    fun `an older read that finishes last is dropped`() {
        val shown = ArrayList<String>()
        val latest = LatestOnly<String> { shown += it }
        val first = latest.start()
        val second = latest.start()
        latest.finish(second, "new")
        latest.finish(first, "old")
        assertEquals(listOf("new"), shown)
    }

    @Test
    fun `a single read is shown`() {
        val shown = ArrayList<String>()
        val latest = LatestOnly<String> { shown += it }
        latest.finish(latest.start(), "only")
        assertEquals(listOf("only"), shown)
    }

    @Test
    fun `the usage view model publishes through it`() {
        val vm = G16dSource.body("ui/viewmodels/StorageUsageViewModel.kt", "fun refresh()")
        assertTrue(vm, vm.contains("latest.start()") && vm.contains("latest.finish("))
    }
}
