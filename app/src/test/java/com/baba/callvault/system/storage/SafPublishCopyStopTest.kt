/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lows row 56: a write whose bound timed out stops copying at the next chunk instead of finishing in the background. */
class SafPublishCopyStopTest {

    private val data = ByteArray(5 * 64 * 1024 + 10) { 7 }

    @Test
    fun `an uninterrupted copy writes everything`() {
        val out = ByteArrayOutputStream()
        val r = SafPublish.copyUnlessStopped(ByteArrayInputStream(data), out, { false })
        assertEquals(StagedPublish.Write.OK, r)
        assertEquals(data.size, out.size())
    }

    @Test
    fun `a timed-out flag set mid-copy stops it at the next chunk`() {
        val timedOut = AtomicBoolean(false)
        val callStarted = false
        val out = ByteArrayOutputStream()
        val r = SafPublish.copyUnlessStopped(ByteArrayInputStream(data), out, { callStarted || timedOut.get() }) { copied ->
            if (copied >= 2 * 64 * 1024) timedOut.set(true)
        }
        assertEquals(StagedPublish.Write.STOPPED, r)
        assertTrue("stopped well before the end: ${out.size()}", out.size() < data.size)
        assertEquals(2 * 64 * 1024, out.size())
    }

    @Test
    fun `a call-start stop still stops it`() {
        val out = ByteArrayOutputStream()
        assertEquals(StagedPublish.Write.STOPPED, SafPublish.copyUnlessStopped(ByteArrayInputStream(data), out, { true }))
        assertEquals(0, out.size())
    }
}
