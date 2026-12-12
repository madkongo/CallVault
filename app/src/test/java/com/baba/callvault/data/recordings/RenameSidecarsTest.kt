/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** C100: the .md transcript and .json details beside a renamed recording follow it. */
class RenameSidecarsTest {

    @Test
    fun `the sidecars of the old name are renamed to the new base`() {
        val plan = RecordingSidecars.renamePlan(
            folderNames = listOf("call.ogg", "call.md", "call.json", "other.md"),
            fromAudio = "call.ogg",
            toAudio = "Dana call.ogg",
        )

        assertEquals(mapOf("call.md" to "Dana call.md", "call.json" to "Dana call.json"), plan)
    }

    @Test
    fun `a sidecar is not moved when one of the new name already exists`() {
        val plan = RecordingSidecars.renamePlan(listOf("call.md", "Dana call.md"), "call.ogg", "Dana call.ogg")
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `a sidecar shared with another audio file of the same base stays`() {
        val plan = RecordingSidecars.renamePlan(listOf("call.ogg", "call.m4a", "call.md"), "call.ogg", "Dana.ogg")
        assertTrue(plan.isEmpty())
    }
}
