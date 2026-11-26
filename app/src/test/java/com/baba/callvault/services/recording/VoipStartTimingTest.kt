/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * C108: how long the work before the capture takes is written to the always-on log, so a slow phone shows up in a report.
 * G03-A (#255): only the identity read (and, for a skip candidate, the confirm wait) runs before the capture now; the
 * caller is read after it opened.
 */
class VoipStartTimingTest {

    @Test
    fun `the line carries the identity read, the confirm wait and says the caller comes after`() {
        assertEquals(
            "app call start: before the capture opened, the identity read took 120 ms and the skip confirm wait 0 ms; the caller is read after it opened",
            VoipStartTiming.line(identityMs = 120L, confirmMs = 0L),
        )
    }

    @Test
    fun `a negative clock step never prints a negative time`() {
        assertEquals(
            "app call start: before the capture opened, the identity read took 0 ms and the skip confirm wait 0 ms; the caller is read after it opened",
            VoipStartTiming.line(identityMs = -5L, confirmMs = -1L),
        )
    }
}
