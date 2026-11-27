/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.IBinder
import com.baba.callvault.server.IRecorderService
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Test

/** W3-G06 §2.4 (NH1): the host is verified right before a path's start; a dead one gets one more bring-up at once. */
class PathReverifyTest {

    private fun host(alive: Boolean?): IRecorderService {
        val b = mockk<IBinder> { if (alive == null) every { isBinderAlive } throws SecurityException() else every { isBinderAlive } returns alive }
        return mockk { every { asBinder() } returns b }
    }

    @Test
    fun `a live host is used, no extra bring-up`() {
        val h = host(true)
        var ups = 0
        assertSame(h, PathReverify.hostForStart(true, null, { h }) { ups++; true })
        assertEquals(0, ups)
    }

    @Test
    fun `a host that died after the bring-up gets one more bring-up, and the start uses the new host`() {
        val dead = host(false)
        val fresh = host(true)
        var current = dead
        var ups = 0
        assertSame(fresh, PathReverify.hostForStart(true, null, { current }) { ups++; current = fresh; true })
        assertEquals(1, ups)
    }

    @Test
    fun `no host after the bring-up said up also gets one more bring-up`() {
        var ups = 0
        assertNull(PathReverify.hostForStart(true, null, { null }) { ups++; false })
        assertEquals(1, ups)
    }

    @Test
    fun `an unreadable liveness keeps today's start`() {
        val h = host(null)
        assertSame(h, PathReverify.hostForStart(true, null, { h }) { error("no bring-up") })
    }

    @Test
    fun `a failed bring-up starts nothing`() {
        assertNull(PathReverify.hostForStart(false, null, { host(true) }) { error("not asked") })
    }

    @Test
    fun `a live host that is not the one the bring-up verified gets one more bring-up (2_4 identity)`() {
        val verified = host(true)
        val replaced = host(true)
        var current = replaced
        var ups = 0
        val got = PathReverify.hostForStart(true, verified.asBinder(), { current }) { ups++; current = verified; true }
        assertSame(verified, got)
        assertEquals(1, ups)
    }
}
