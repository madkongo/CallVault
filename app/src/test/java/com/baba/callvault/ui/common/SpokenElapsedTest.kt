/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

/** G11-C §4.5 (N2-147, L14): the live card is spoken in whole minutes, so TalkBack re-reads it once a minute, not every second. */
class SpokenElapsedTest {

    @Test
    fun zero_to_fifty_nine_seconds_is_less_than_a_minute() {
        listOf(0L, 1_000L, 59_000L, 59_999L).forEach { assertEquals(0, SpokenElapsed.wholeMinutes(it)) }
    }

    @Test
    fun the_minute_changes_only_on_the_minute() {
        assertEquals(1, SpokenElapsed.wholeMinutes(60_000L))
        assertEquals(1, SpokenElapsed.wholeMinutes(119_999L))
        assertEquals(2, SpokenElapsed.wholeMinutes(120_000L))
        assertEquals(61, SpokenElapsed.wholeMinutes(3_661_000L))
    }

    @Test
    fun a_negative_reading_is_less_than_a_minute() {
        assertEquals(0, SpokenElapsed.wholeMinutes(-5_000L))
    }
}
