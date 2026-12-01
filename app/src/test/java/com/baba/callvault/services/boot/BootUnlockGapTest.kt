/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.data.health.CallLogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** N2-019 (design W1-G04 §6b, 8.1 BootUnlockGapTest): the calls between the restart and the first unlock, counted from positive evidence only. */
class BootUnlockGapTest {
    private val boot = 1_000_000L
    private val unlock = boot + 120_000L

    private fun call(at: Long, seconds: Long = 30, incoming: Boolean = true) = CallLogEntry(startedAt = at, durationSeconds = seconds, isIncoming = incoming, label = null)
    private fun missed(entries: List<CallLogEntry>, observed: List<Long> = emptyList(), inc: Boolean = true, out: Boolean = true) =
        BootUnlockGap.missed(entries, observed, boot, unlock, inc, out)

    @Test fun `an answered call between the restart and the unlock is counted`() =
        assertEquals(1, missed(listOf(call(boot + 10_000))).size)

    @Test fun `a call before the boot or after the unlock is not counted`() {
        assertEquals(0, missed(listOf(call(boot - 1), call(unlock + 1))).size)
    }

    @Test fun `an unanswered or very short call is not counted`() =
        assertEquals(0, missed(listOf(call(boot + 10_000, seconds = 0), call(boot + 20_000, seconds = BootUnlockGap.MIN_ANSWERED_SECONDS - 1))).size)

    @Test fun `a call the recorder saw is not counted`() {
        val seen = call(boot + 10_000, seconds = 30)
        assertEquals(0, missed(listOf(seen), observed = listOf(seen.startedAt + 30_000L)).size)
    }

    @Test fun `a direction CallVault is not set to record is not counted`() {
        val entries = listOf(call(boot + 10_000, incoming = true), call(boot + 40_000, incoming = false))
        assertEquals(listOf(false), missed(entries, inc = false, out = true).map { it.isIncoming })
        assertEquals(listOf(true), missed(entries, inc = true, out = false).map { it.isIncoming })
    }

    @Test fun `a clock that moved since the locked boot voids the count, and a missing note counts nothing`() {
        assertTrue(BootUnlockGap.clockUnmoved(boot, boot + 5_000))
        assertFalse(BootUnlockGap.clockUnmoved(boot, boot + BootUnlockGap.CLOCK_TOLERANCE_MS + 1))
        assertFalse(BootUnlockGap.clockUnmoved(0L, boot))
    }
}
