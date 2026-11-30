/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.content.Context
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** W3-G13 §17.3: every refusal and failure is TOLD, not only logged. The rows Home shows come from this state. */
class TrustNoticesTest {
    private val ctx = mockk<Context>(relaxed = true)
    private val day = TrustNotices.RefusalDay.MS

    @Before fun setUp() = TrustNotices.forgetForTest()
    @After fun tearDown() = TrustNotices.forgetForTest()

    private fun rows(now: Long) = TrustNotices.rows(TrustNotices.state.value, now)

    @Test fun `a clean state tells nothing`() = assertTrue(rows(1_000).isEmpty())

    @Test fun `a refusal shows the blocked notice for a day, then it lapses`() {
        TrustNotices.onRefused(ctx, DeliveryCause.FOREIGN_SECRET, nowMs = 1_000)
        assertEquals(listOf(TrustNotices.Row.BLOCKED_RECORDER), rows(2_000))
        assertTrue(rows(1_000 + day).isEmpty())
    }

    @Test fun `a dismissed notice stays gone for that day and returns with the next day's refusal`() {
        TrustNotices.onRefused(ctx, DeliveryCause.NOT_HELD_PID, nowMs = 1_000)
        TrustNotices.dismissBlocked()
        TrustNotices.onRefused(ctx, DeliveryCause.NOT_HELD_PID, nowMs = 5_000)
        assertTrue("same day: not raised again", rows(6_000).isEmpty())
        TrustNotices.onRefused(ctx, DeliveryCause.NOT_HELD_PID, nowMs = 1_000 + day + 1)
        assertEquals(listOf(TrustNotices.Row.BLOCKED_RECORDER), rows(1_000 + day + 2))
    }

    @Test fun `the key row shows while the key channel is failed and goes when it is cleared`() {
        TrustNotices.onKeyChannelFailed(ctx)
        assertEquals(listOf(TrustNotices.Row.KEY_CHANNEL_FAILED), rows(1))
        TrustNotices.onKeyChannelCleared(ctx)
        assertTrue(rows(1).isEmpty())
    }

    @Test fun `a start that failed on identity is told until a start works`() {
        TrustNotices.onNotRecorded(TrustNotices.NotRecorded.IDENTITY_CHECK_TIMEOUT)
        assertEquals(listOf(TrustNotices.Row.IDENTITY_CHECK_TIMEOUT), rows(1))
        TrustNotices.onNotRecorded(TrustNotices.NotRecorded.RECORDER_REFUSED_CALLER)
        assertEquals(listOf(TrustNotices.Row.RECORDER_REFUSED_CALLER), rows(1))
        TrustNotices.onStartWorked()
        assertTrue(rows(1).isEmpty())
    }

    @Test fun `the identity retry tells a second timeout and a refusal, and a working start clears it`() {
        try { RecorderIdentityRetry.call(sleep = {}) { throw SecurityException(RecorderClientPolicy.TIMED_OUT_MESSAGE) } } catch (_: SecurityException) { }
        assertEquals(listOf(TrustNotices.Row.IDENTITY_CHECK_TIMEOUT), rows(1))
        try { RecorderIdentityRetry.call(sleep = {}) { throw SecurityException(RecorderClientPolicy.REFUSED_MESSAGE) } } catch (_: SecurityException) { }
        assertEquals(listOf(TrustNotices.Row.RECORDER_REFUSED_CALLER), rows(1))
        RecorderIdentityRetry.call(sleep = {}) { "ok" }
        assertTrue(rows(1).isEmpty())
    }

    @Test fun `a timeout the retry recovers from leaves nothing told, and a probe never tells`() {
        var calls = 0
        RecorderIdentityRetry.call(sleep = {}) { if (calls++ == 0) throw SecurityException(RecorderClientPolicy.TIMED_OUT_MESSAGE) else "ok" }
        assertTrue(rows(1).isEmpty())
        try { RecorderIdentityRetry.call(sleep = {}, tell = false) { throw SecurityException(RecorderClientPolicy.REFUSED_MESSAGE) } } catch (_: SecurityException) { }
        assertTrue(rows(1).isEmpty())
    }
}
