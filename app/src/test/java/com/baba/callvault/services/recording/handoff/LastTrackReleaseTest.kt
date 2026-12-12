/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps item 104: the last invalidated track is stopped, closed and collected, in that order, when no rebuild follows. */
class LastTrackReleaseTest {
    @Test
    fun `the last track is stopped then closed then collected`() {
        val calls = mutableListOf<String>()
        val out = LastTrackRelease.run(
            track = "track", map = "cblk",
            stop = { calls += "stop"; true },
            closeMap = { calls += "close" },
            collect = { calls += "collect" },
        )
        assertEquals(listOf("stop", "close", "collect"), calls)
        assertEquals(LastTrackRelease.Outcome(true, true, true), out)
    }

    @Test
    fun `a refused stop or a failing close does not skip the rest of the release`() {
        val calls = mutableListOf<String>()
        val out = LastTrackRelease.run(
            track = "track", map = "cblk",
            stop = { calls += "stop"; error("refused") },
            closeMap = { calls += "close"; error("closed already") },
            collect = { calls += "collect" },
        )
        assertEquals(listOf("stop", "close", "collect"), calls)
        assertEquals(LastTrackRelease.Outcome(false, false, true), out)
    }

    @Test
    fun `with nothing held nothing is touched`() {
        val out = LastTrackRelease.run<String, String>(null, null, { true }, {}, {})
        assertEquals(LastTrackRelease.Outcome(null, false, false), out)
    }
}
