/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertFalse
import org.junit.Test

/** BabApps #522 round 3b: a clear that lands between the epoch check and the confirmation is not undone. */
class A11yEpochRaceTest {
    private class Fake : A11yUidAccess {
        var list = mutableListOf(10320)
        override fun readDump(): String? = "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        override fun write(uids: List<Int>): Int { list = uids.toMutableList(); return 0 }
    }

    @Test fun `a clear injected between the epoch check and the confirmation stands`() {
        var armed = false
        lateinit var k: A11yUidKeeper
        k = A11yUidKeeper(Fake(), { if (armed) { armed = false; k.clearConfirmation() }; 0L })
        armed = true
        k.assertList(A11yWord.REASSERT, A11yWord.NEAR_SILENCED)
        assertFalse(k.isConfirmedWithin(10_000L))
    }
}
