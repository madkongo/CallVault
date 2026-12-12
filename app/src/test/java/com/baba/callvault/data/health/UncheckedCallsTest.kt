/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G12-A2 (design W3-G12 §3.2, §9 UncheckedSoftLineTest): what Home's soft line counts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UncheckedCallsTest {

    private lateinit var unchecked: UncheckedCalls
    private val day = 24L * 60 * 60 * 1000
    private val now = 100 * day

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        unchecked = UncheckedCalls(app.getSharedPreferences("cv_setup_health", Context.MODE_PRIVATE).also { it.edit().clear().commit() })
    }

    private fun result(notJudged: List<NotJudgedCall> = emptyList(), pending: List<PendingCall> = emptyList()) =
        SweepResult(emptyList(), 0L, notJudged = notJudged, pending = pending)

    private fun nj(at: Long, why: NotJudgedWhy = NotJudgedWhy.AMBIGUOUS) = NotJudgedCall(at, true, why)

    @Test
    fun `ambiguous and before-history calls of the last thirty days count, older ones do not`() {
        unchecked.record(now, result(notJudged = listOf(nj(now - 2 * day), nj(now - 10 * day, NotJudgedWhy.BEFORE_HISTORY), nj(now - 40 * day))), emptyList())
        assertEquals(2, unchecked.count(now))
        assertEquals(now - 10 * day, unchecked.oldestCounted(now))
    }

    @Test
    fun `a pending call counts only after seven days of waiting`() {
        unchecked.record(now, result(pending = listOf(PendingCall(now - day, true, ReadFailure.HISTORY))), emptyList())
        assertEquals(0, unchecked.count(now + 6 * day))
        assertEquals(1, unchecked.count(now + 8 * day))
    }

    @Test
    fun `a sweep that read everything clears the pending state`() {
        unchecked.record(now, result(pending = listOf(PendingCall(now - day, true, ReadFailure.HISTORY))), emptyList())
        unchecked.record(now + day, result(), emptyList())
        assertEquals(0, unchecked.count(now + 20 * day))
    }

    @Test
    fun `nothing stored counts nothing`() {
        assertEquals(0, unchecked.count(now))
        assertNull(unchecked.oldestCounted(now))
    }

    @Test
    fun `call-log steps are kept for the report, newest ten`() {
        val steps = (1..12).map { CallLogStep(BackStep(0, 1, 60_000L + it, true), it.toLong(), it.toLong() + 100) }
        unchecked.record(now, result(), steps)
        assertEquals(10, unchecked.steps().size)
        assertEquals(12L, unchecked.steps().last().olderCallAt)
    }
}
