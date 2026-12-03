/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.os.OperationCanceledException
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** N2-019 r3 (LEFT-3): a provider query is cancelled at its bound, and only OUR cancellation is called a timeout. No wall-clock assertion: the query waits for the cancel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BoundedQueryTest {
    @Test fun `a query that hangs is cancelled at the bound and reported as timed out with its cause`() {
        try {
            BoundedQuery.within(20L) { signal ->
                val cancelled = CountDownLatch(1)
                signal.setOnCancelListener { cancelled.countDown() }
                cancelled.await()
                throw OperationCanceledException("cancelled")
            }
            fail("expected a timeout")
        } catch (e: BoundedQuery.TimedOut) {
            assertEquals(20L, e.afterMs)
            assertTrue(e.cause is OperationCanceledException)
        }
    }

    @Test fun `a query that answers returns its value`() {
        assertEquals(7, BoundedQuery.within(60_000L) { 7 })
    }

    @Test fun `another failure keeps its own class and is not called a timeout`() {
        val boom = IllegalStateException("provider died")
        try {
            BoundedQuery.within(60_000L) { throw boom }
            fail("expected the failure")
        } catch (e: Exception) {
            assertSame(boom, e)
        }
    }

    @Test fun `a cancellation that was not ours is not called a timeout`() {
        val other = OperationCanceledException("someone else")
        try {
            BoundedQuery.within(60_000L) { throw other }
            fail("expected the cancellation")
        } catch (e: Exception) {
            assertSame(other, e)
        }
    }
}
