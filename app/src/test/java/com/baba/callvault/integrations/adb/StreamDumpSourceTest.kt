/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496 round 3 M3: the dedicated reader keeps at most the cap, says when it cut the text short, and reads nothing it does not need. */
class StreamDumpSourceTest {

    private fun src(stream: InputStream?) = StreamDumpSource { stream }

    @Test
    fun aShortDumpIsReadWholeAndNotTruncated() {
        val r = src(ByteArrayInputStream("hello".toByteArray())).read(64)!!
        assertEquals("hello", String(r.bytes))
        assertFalse(r.truncated)
    }

    @Test
    fun aDumpOfExactlyTheCapIsNotTruncated() {
        val r = src(ByteArrayInputStream(ByteArray(64) { 'a'.code.toByte() })).read(64)!!
        assertEquals(64, r.bytes.size)
        assertFalse(r.truncated)
    }

    @Test
    fun aDumpOverTheCapIsCutAtTheCapAndSaysSo() {
        val r = src(ByteArrayInputStream(ByteArray(10_000) { 'a'.code.toByte() })).read(64)!!
        assertEquals(64, r.bytes.size)
        assertTrue(r.truncated)
    }

    @Test
    fun noStreamIsNoConnection() = assertNull(src(null).read(64))

    @Test
    fun aReadThatFailsThrowsForTheReaderToClassify() {
        val failing = object : InputStream() { override fun read(): Int = throw IOException("secret key material") }
        try {
            src(failing).read(64)
            org.junit.Assert.fail("a failing stream must throw")
        } catch (e: IOException) {
            assertTrue(true)
        }
    }

    @Test
    fun theStreamIsClosedEvenWhenTheReadFails() {
        var closed = false
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("x")
            override fun close() { closed = true }
        }
        runCatching { src(failing).read(64) }
        assertTrue(closed)
    }
}
