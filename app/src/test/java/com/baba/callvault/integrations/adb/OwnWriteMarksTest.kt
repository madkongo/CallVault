/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnWriteMarksTest {
    private var now = 0L
    private val marks = OwnWriteMarks(clock = { now })

    @Test fun `an unmarked value is not ours`() {
        assertFalse(marks.isRecent(0))
        assertFalse(marks.isRecent(1))
    }

    @Test fun `the late off after our on is still ours inside the grace and not after it`() {
        marks.mark(0); now = 1_000; marks.mark(1)
        now = 2_999; assertTrue(marks.isRecent(0))
        now = 4_000; assertFalse(marks.isRecent(0))
        assertTrue(marks.isRecent(1))
    }

    @Test fun `a mark that was taken back leaves the earlier opposite mark whole`() {
        marks.mark(0); now = 1_000; marks.mark(1); marks.unmark(1)
        now = 8_000
        assertTrue("the 0 was never replaced", marks.isRecent(0))
        assertFalse(marks.isRecent(1))
    }

    @Test fun `marking the same value again renews it and a values other than 0 or 1 is ignored`() {
        marks.mark(1); now = 9_000; marks.mark(1); now = 15_000
        assertTrue(marks.isRecent(1))
        marks.mark(7)
        assertFalse(marks.isRecent(7))
    }

    @Test fun `marks written from several threads never throw or tear`() {
        val real = OwnWriteMarks(clock = { System.nanoTime() / 1_000_000 })
        val threads = (0 until 4).map { t -> Thread { repeat(5_000) { real.mark(it % 2); real.isRecent(t % 2); if (it % 7 == 0) real.unmark(it % 2) } } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        real.unmarkAll()
        assertFalse(real.isRecent(0) || real.isRecent(1))
    }

    @Test fun `a pending on does not start the grace of the off until it is confirmed`() {
        marks.mark(0); now = 1_000; marks.markPending(1)
        now = 9_000 // a slow recorder round trip: the grace must not have been running
        assertTrue(marks.isRecent(0))
        marks.confirm(1)
        now = 11_900
        assertFalse("the off's own window ended", marks.isRecent(0))
    }

    @Test fun `the grace runs from the confirmation`() {
        marks.mark(0); now = 1_000; marks.markPending(1); now = 5_000; marks.confirm(1)
        now = 7_900; assertTrue(marks.isRecent(0))
        now = 8_100; assertFalse(marks.isRecent(0))
    }

    @Test fun `taking back a pending on keeps an earlier successful on`() {
        marks.markPending(1); marks.confirm(1)
        now = 2_000
        marks.markPending(1) // a retry
        marks.unmark(1)
        assertTrue("the earlier on was written", marks.isRecent(1))
    }

    @Test fun `taking back a pending on with nothing before it leaves none`() {
        marks.markPending(1); marks.unmark(1)
        assertFalse(marks.isRecent(1))
    }
}
