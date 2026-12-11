/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.7, G16 L10): the sweep's "differs only in case" journal line printed both recording names raw.
 * It now prints their stamps, as every other Drive journal line does.
 */
class CaseOnlyNotePrivacyTest {

    @Test
    fun theCaseOnlyNoteNamesTheStampsOnly() {
        val note = DriveCopyHandler.caseOnlyNote(
            "20261106_100000.000+0200_in_Dana Shapiro.ogg",
            "20261106_100000.000+0200_in_dana shapiro.ogg",
        ).render()
        assertEquals(
            "stamp=20261106100000000.ogg dir=in: Drive holds stamp=20261106100000000.ogg dir=in, which differs only in case; not treated as this recording's copy",
            note,
        )
    }
}
