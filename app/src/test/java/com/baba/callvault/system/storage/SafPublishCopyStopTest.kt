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

    private class Clock { var ms = 0L; fun now() = ms * 1_000_000L }

    @Test
    fun `a slow copy that keeps moving after the bound timed out still completes`() {
        val clock = Clock()
        val guard = SafPublish.StallGuard(stallMs = 30_000L, clock = clock::now)
        val timedOut = AtomicBoolean(true) // the bound gave up long ago
        val out = ByteArrayOutputStream()
        val r = SafPublish.copyUnlessStopped(ByteArrayInputStream(data), out, { timedOut.get() && guard.stalled() }) {
            clock.ms += 20_000L // each chunk takes 20 s: slow, but under the stall window
            guard.moved()
        }
        assertEquals(StagedPublish.Write.OK, r)
        assertEquals(data.size, out.size())
    }

    @Test
    fun `a copy that stalls after the bound timed out stops and the private source is untouched`() {
        val clock = Clock()
        val guard = SafPublish.StallGuard(stallMs = 30_000L, clock = clock::now)
        val timedOut = AtomicBoolean(true)
        val src = java.io.File.createTempFile("priv", ".ogg").also { it.writeBytes(data) }
        try {
            val out = ByteArrayOutputStream()
            var chunks = 0
            val r = SafPublish.copyUnlessStopped(src.inputStream(), out, { timedOut.get() && guard.stalled() }) {
                chunks++
                clock.ms += if (chunks == 2) 31_000L else 1_000L // the second chunk hangs past the window
                if (chunks != 2) guard.moved()
            }
            assertEquals(StagedPublish.Write.STOPPED, r)
            assertTrue(out.size() < data.size)
            assertTrue("the private copy is kept", src.exists() && src.length() == data.size.toLong())
        } finally { src.delete() }
    }

    @Test
    fun `a stall before the bound timed out does not stop the copy`() {
        val clock = Clock()
        val guard = SafPublish.StallGuard(stallMs = 30_000L, clock = clock::now)
        val out = ByteArrayOutputStream()
        val r = SafPublish.copyUnlessStopped(ByteArrayInputStream(data), out, { false || (false && guard.stalled()) }) { clock.ms += 60_000L }
        assertEquals(StagedPublish.Write.OK, r)
    }

    @Test
    fun `a call-start stop still stops it`() {
        val out = ByteArrayOutputStream()
        assertEquals(StagedPublish.Write.STOPPED, SafPublish.copyUnlessStopped(ByteArrayInputStream(data), out, { true }))
        assertEquals(0, out.size())
    }
}
