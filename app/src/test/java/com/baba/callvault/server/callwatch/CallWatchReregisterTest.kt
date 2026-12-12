/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server.callwatch

import android.os.IBinder
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** rv-callwatch-build-sf HIGH: after telephony.registry dies the watch retries with backoff until LIVE, and death recipients never pile up. */
class CallWatchReregisterTest {
    private val log = CallWatchLog({ 0L })
    private val slept = mutableListOf<Long>()

    @Test fun `a registry that is not back yet is retried with growing waits until LIVE`() {
        val answers = ArrayDeque(listOf("FAILED(shape)", "FAILED(no_callback)", "LIVE"))
        assertTrue(CallWatchReregister.run({ answers.removeFirst() }, { true }, { slept += it }, log))
        assertEquals(3, slept.size)
        assertTrue(slept.zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun `a disarm stops the retries`() {
        var wanted = true
        assertFalse(CallWatchReregister.run({ wanted = false; "FAILED(shape)" }, { wanted }, { slept += it }, log))
        assertEquals(1, slept.size)
    }

    @Test fun `the retries are bounded and the give-up is logged`() {
        assertFalse(CallWatchReregister.run({ "FAILED(shape)" }, { true }, { slept += it }, log))
        assertEquals(CallWatchReregister.BACKOFF_MS.size, slept.size)
        assertTrue(slept.size > 1)
        assertTrue(log.snapshot().any { it.contains("CW_REG gave_up") })
    }

    @Test fun `linking a new registry binder unlinks the old recipient first`() {
        val first = mockk<IBinder>(relaxed = true)
        val second = mockk<IBinder>(relaxed = true)
        val link = DeathLink()
        val r1 = IBinder.DeathRecipient {}
        link.link(first, r1)
        link.link(first, IBinder.DeathRecipient {})
        verify(exactly = 1) { first.linkToDeath(any(), 0) }
        link.link(second, IBinder.DeathRecipient {})
        verify(exactly = 1) { first.unlinkToDeath(r1, 0) }
        verify(exactly = 1) { second.linkToDeath(any(), 0) }
    }
}
