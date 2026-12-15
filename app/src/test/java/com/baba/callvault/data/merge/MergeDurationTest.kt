/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import org.junit.Assert.assertEquals
import org.junit.Test

class MergeDurationTest {
    @Test fun splitRoundsMeasuredParts() {
        assertEquals(10L, MergeService.catalogSeconds(9_877_334L, emptyList()))
        assertEquals(8L, MergeService.catalogSeconds(7_765_334L, emptyList()))
    }

    @Test fun roundsHalfSecondsUp() {
        for ((us, seconds) in listOf(
            0L to 0L, 499_999L to 0L, 500_000L to 1L, 500_001L to 1L,
            1_000_000L to 1L, 2_499_999L to 2L, 2_500_000L to 3L,
            Long.MAX_VALUE to 9_223_372_036_855L,
        )) {
            assertEquals("$us us", seconds, MergeService.catalogSeconds(us, emptyList()))
        }
    }

    @Test fun joinRoundsOnlyAfterSumming() {
        val first = AudioConcat.PartBoundary(0, 463, 0L, 9_877_334L, 0L, 0L)
        val second = AudioConcat.PartBoundary(463, 364, first.durationUs, 7_765_334L, 0L, 0L)
        assertEquals(18L, MergeService.catalogSeconds(null, listOf(first, second)))
        val shorter = second.copy(durationUs = 7_600_000L)
        assertEquals(17L, MergeService.catalogSeconds(null, listOf(first, shorter)))
    }
}
