/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** BabApps #533 R2-2: the recorder's own age, not the time since boot a bare app_process would report. */
class RecorderUptimeTest {

    @Before @After fun reset() = RecorderUptime.forgetForTest()

    @Test
    fun `the age counts from the stamp main() took, and the first stamp wins`() {
        RecorderUptime.mark(10_000L)
        RecorderUptime.mark(99_000L)
        assertEquals(5_000L, RecorderUptime.ageMs(15_000L, platformStartElapsedMs = 0L))
        assertEquals("the platform value is ignored once the recorder stamped itself", 5_000L, RecorderUptime.ageMs(15_000L, platformStartElapsedMs = 1L))
    }

    @Test
    fun `with no stamp a platform start of 0 means unknown, never the time since boot`() {
        assertEquals(0L, RecorderUptime.ageMs(500_000_000L, platformStartElapsedMs = 0L))
        assertEquals(1_000L, RecorderUptime.ageMs(6_000L, platformStartElapsedMs = 5_000L))
    }
}
