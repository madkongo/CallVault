/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-D2 r2 Kotlin M1: a binder call into a wedged stale daemon never holds the swap's shared worker. */
class StaleBinderCallsTest {
    private val release = CountDownLatch(1)

    /** A binder call that cannot be interrupted: it ignores interrupts until released. */
    private fun wedge(): Int {
        while (release.count > 0L) { try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { /* a hung binder ignores it */ } }
        return 1
    }

    @After fun cleanUp() { release.countDown(); BoundedCall.forgetForTest() }

    @Test fun `a wedged stale-daemon call does not make an ordinary swap read wait behind it`() {
        // The stale daemon's binder call hangs for good (SIGSTOP, a hung process): the caller gives up at its bound.
        assertTrue(StaleBinderCalls.run(50L) { wedge() } is BoundedResult.TimedOut)
        // The swap's own bounded read (successor arrival, killOthers) must still run at once on ITS worker.
        assertEquals("an ordinary swap read is not queued behind the wedged call", 7, SwapStartGate.bounded(5_000L) { 7 })
    }

    @Test fun `while one stale call is wedged the next one is refused at once, that run only`() {
        assertTrue(StaleBinderCalls.run(50L) { wedge() } is BoundedResult.TimedOut)
        assertTrue("not queued, not started", StaleBinderCalls.run(5_000L) { 2 } is BoundedResult.Busy)
        release.countDown()
    }

    @Test fun `a finished stale call frees the slot for the next one`() {
        assertEquals(3, StaleBinderCalls.runOrNull(5_000L) { 3 })
        assertEquals(4, StaleBinderCalls.runOrNull(5_000L) { 4 })
    }

    @Test fun `the wiring reads the stale handle only through the stale calls, never the shared swap worker`() {
        val text = listOf("app/src/main/java/com/baba/callvault/server/SideloadHandoverWiring.kt", "src/main/java/com/baba/callvault/server/SideloadHandoverWiring.kt")
            .map { File(it) }.first { it.exists() }.readText()
        assertFalse(text.contains("SwapStartGate.bounded"))
        assertTrue(text.contains("StaleBinderCalls.runOrNull("))
    }
}
