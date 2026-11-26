/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.data.transcripts.db.FolderHealthEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #431 round 4, M1: when an unreadable folder counts as PERSISTENT. Pure rules, no IO. */
class FolderHealthRulesTest {

    private val f = "content://fake.drive/tree/drive%3ARec"
    private val h = 60L * 60 * 1000
    private val t0 = 1_000_000_000_000L

    private fun fail(prev: FolderHealthEntry?, at: Long, cause: Boolean = false) = FolderHealthRules.next(prev, f, ok = false, persistentCause = cause, now = at)

    /** Attempts every [everyHours] hours from t0 until [untilHours]. */
    private fun run(everyHours: Long, untilHours: Long, cause: Boolean = false): FolderHealthEntry? {
        var row: FolderHealthEntry? = null
        var at = 0L
        while (at <= untilHours) { row = fail(row, t0 + at * h, cause); at += everyHours }
        return row
    }

    private fun stateAfter(everyHours: Long, hours: Long) = FolderHealthRules.stateOf(run(everyHours, hours), t0 + hours * h)

    @Test
    fun `a folder that never failed is healthy`() = assertEquals(FolderState.HEALTHY, FolderHealthRules.stateOf(null, t0))

    @Test
    fun `an offline folder is transient for the first 71 hours however often it is tried`() {
        assertEquals(FolderState.TRANSIENT, stateAfter(everyHours = 6, hours = 71))
        assertEquals(FolderState.TRANSIENT, stateAfter(everyHours = 1, hours = 71))
    }

    @Test
    fun `after 72 hours with attempts spaced 6 hours apart it is persistent`() = assertEquals(FolderState.PERSISTENT, stateAfter(everyHours = 6, hours = 72))

    @Test
    fun `attempts closer than 6 hours do not count, so rapid retries cannot make it persistent`() {
        // Retries every 2 hours for the first 20 hours (4 counted at most: 0, 6, 12, 18), then silence, then a check at 80 hours.
        val rapid = run(everyHours = 2, untilHours = 5) // 3 attempts inside 6 hours: only the first counts
        assertEquals(1, rapid!!.countedAttempts)
        assertEquals(FolderState.TRANSIENT, FolderHealthRules.stateOf(rapid, t0 + 80 * h))
    }

    @Test
    fun `an app that did not run for days has too few attempts to trip it`() {
        val row = fail(fail(null, t0), t0 + 80 * h) // two attempts only, 80 hours apart
        assertEquals(FolderState.TRANSIENT, FolderHealthRules.stateOf(row, t0 + 80 * h))
    }

    @Test
    fun `one success resets everything`() {
        val row = run(everyHours = 6, untilHours = 80)
        assertNull(FolderHealthRules.next(row, f, ok = true, persistentCause = false, now = t0 + 81 * h))
    }

    @Test
    fun `a clock that moves backwards starts a new episode instead of firing`() {
        val row = run(everyHours = 6, untilHours = 78)
        val after = fail(row, t0 + 10 * h)!!
        assertEquals(FolderState.TRANSIENT, FolderHealthRules.stateOf(after, t0 + 10 * h))
        assertEquals(0L, after.notifiedFirstFailureMs)
        assertEquals(t0 + 10 * h, after.firstFailureMs)
    }

    @Test
    fun `a lost grant or a gone folder is persistent at once`() {
        assertEquals(FolderState.PERSISTENT, FolderHealthRules.stateOf(fail(null, t0, cause = true), t0))
    }

    @Test
    fun `a cause that went away is transient again`() {
        val row = fail(fail(null, t0, cause = true), t0 + h, cause = false)
        assertEquals(FolderState.TRANSIENT, FolderHealthRules.stateOf(row, t0 + h))
    }
}
