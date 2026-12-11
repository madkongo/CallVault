/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G09-A r1 finding 5: the Home card names the value before a deleting setting is applied, in the same line the import dialog uses. */
class DeletingUseLineTest {

    @Test
    fun `a retention reading shows the safe value and the stored one`() {
        val line = DeletingSettings.useLine(DeletingSettings.RETENTION_LOCAL, 45)!!
        assertEquals(DeletingSettings.Id.KEEP_LOCAL, line.id)
        assertEquals(setOf(DeletingSettings.RETENTION_LOCAL), line.keys)
        assertEquals(0, line.from)
        assertEquals(45, line.to)
        assertEquals(DeletingSettings.Id.KEEP_DRIVE, DeletingSettings.useLine(DeletingSettings.RETENTION_DRIVE, 30)!!.id)
    }

    @Test
    fun `the space limit and the shortest call name their value as a number of bytes and seconds`() {
        val cap = DeletingSettings.useLine(DeletingSettings.STORAGE_CAP, 3_221_225_472L)!!
        assertEquals(DeletingSettings.Id.SPACE_LIMIT, cap.id)
        assertEquals(0L, cap.from)
        assertEquals(3_221_225_472L, cap.to)
        val min = DeletingSettings.useLine(DeletingSettings.MIN_DURATION, 10)!!
        assertEquals(DeletingSettings.Id.MIN_LENGTH, min.id)
        assertEquals(10, min.to)
    }

    @Test
    fun `the link and the after-call pair delete nothing on their own, so they get no line`() {
        assertNull(DeletingSettings.useLine(DeletingSettings.RETENTION_LINKED, true))
        assertNull(DeletingSettings.useLine(DeletingSettings.AFTER_CALL_MODE, "ask"))
        assertNull(DeletingSettings.useLine("show_toasts", true))
    }

    @Test
    fun `a missing reading gives no line`() {
        assertNull(DeletingSettings.useLine(DeletingSettings.RETENTION_LOCAL, null))
    }
}
