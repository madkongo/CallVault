/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G03-A r2 (A1-2): the mode-owner reflection is tried once per process; "absent" is cached too. */
class ResolveOnceTest {
    @Test fun `an absent method is looked for once`() {
        var lookups = 0
        val r = ResolveOnce<String> { lookups++; throw NoSuchMethodException("getModeOwnerUid") }
        assertNull(r.get()); assertNull(r.get()); assertNull(r.get())
        assertEquals(1, lookups)
    }

    @Test fun `a found method is looked for once`() {
        var lookups = 0
        val r = ResolveOnce { lookups++; "m" }
        assertEquals("m", r.get()); assertEquals("m", r.get())
        assertEquals(1, lookups)
    }
}
