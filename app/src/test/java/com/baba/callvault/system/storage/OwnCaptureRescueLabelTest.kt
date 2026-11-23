/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.health.CallLogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A file of the app's own capture that ran on past its call (stopped by the stuck-mic heal) is matched as a whole call. */
class OwnCaptureRescueLabelTest {
    private val start = 10_000_000L
    private val call = CallLogEntry(startedAt = start - 5_000, durationSeconds = 120, isIncoming = true, label = "x")
    private val cutAt = start + 120_000 + 6 * 60_000 // last write six minutes after the call ended

    @Test
    fun a_file_whose_last_write_is_minutes_after_its_call_is_matched_as_the_complete_call() {
        assertEquals(call, CutOffRescuePolicy.matchCompleteCall(listOf(call), start, cutAt))
    }

    @Test
    fun the_cut_off_match_would_miss_it_which_is_why_the_complete_match_is_the_one_used() {
        assertNull(CutOffRescuePolicy.matchCall(listOf(call), start, cutAt))
    }
}
