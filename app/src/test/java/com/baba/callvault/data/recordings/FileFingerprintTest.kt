/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C100: what a recording looks like from its bytes, so a renamed file can be told from any other file of its size. */
class FileFingerprintTest {

    private fun bytes(size: Int, seed: Int = 1) = ByteArray(size) { ((it * 31 + seed) % 251).toByte() }

    private fun fp(data: ByteArray, mtime: Long = 1_000L) =
        FileFingerprint.compute(data.size.toLong(), mtime) { offset, length -> data.copyOfRange(offset.toInt(), (offset + length).toInt().coerceAtMost(data.size)) }

    @Test
    fun `the same bytes give the same fingerprint, whatever the file is called`() {
        assertEquals(fp(bytes(300_000)), fp(bytes(300_000)))
    }

    @Test
    fun `a change in the first 64 KB or the last 64 KB changes it`() {
        val base = bytes(300_000)
        val head = base.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val tail = base.copyOf().also { it[299_990] = (it[299_990] + 1).toByte() }
        assertNotEquals(fp(base).hash, fp(head).hash)
        assertNotEquals(fp(base).hash, fp(tail).hash)
    }

    @Test
    fun `a file smaller than the two windows is still fingerprinted`() {
        assertEquals(fp(bytes(1_000)), fp(bytes(1_000)))
        assertNotEquals(fp(bytes(1_000)).hash, fp(bytes(1_000, seed = 2)).hash)
    }

    @Test
    fun `it survives being stored as text`() {
        val f = fp(bytes(200_000), mtime = 123_456L)
        assertEquals(f, FileFingerprint.parse(f.encode()))
    }

    @Test
    fun `unreadable text is no fingerprint`() {
        assertNull(FileFingerprint.parse(null))
        assertNull(FileFingerprint.parse(""))
        assertNull(FileFingerprint.parse("v9:1:2:abc"))
        assertNull(FileFingerprint.parse("v1:x:2:abc"))
    }

    @Test
    fun `two files are the same file only with the same size and bytes and a modification time within two seconds`() {
        val a = fp(bytes(200_000), mtime = 10_000L)
        assertTrue(FileFingerprint.isSameFile(a, fp(bytes(200_000), mtime = 11_999L)))
        assertFalse("a rename keeps the time, anything further off is another file", FileFingerprint.isSameFile(a, fp(bytes(200_000), mtime = 12_001L)))
        assertFalse(FileFingerprint.isSameFile(a, fp(bytes(200_000, seed = 9), mtime = 10_000L)))
        assertFalse(FileFingerprint.isSameFile(a, fp(bytes(200_001), mtime = 10_000L)))
    }
}
