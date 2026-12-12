/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #519 item 4: `/proc/self/attr/current` ends in a NUL, which `trim()` keeps; the identity line then carried a stray byte. */
class SeLinuxContextTextTest {

    @Test
    fun aTrailingNulAndNewlineAreStripped() {
        assertEquals("u:r:magisk:s0", AudioAttribution.cleanContext("u:r:magisk:s0\u0000"))
        assertEquals("u:r:shell:s0", AudioAttribution.cleanContext("u:r:shell:s0\u0000\n"))
        assertEquals("u:r:shell:s0", AudioAttribution.cleanContext("  u:r:shell:s0 \n"))
    }

    @Test
    fun anEmptyReadIsSaidAsUnreadable() {
        assertEquals("<unreadable>", AudioAttribution.cleanContext("\u0000"))
        assertEquals("<unreadable>", AudioAttribution.cleanContext(""))
    }
}
