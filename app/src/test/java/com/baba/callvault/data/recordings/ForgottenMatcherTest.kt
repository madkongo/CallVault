/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A forgotten call is offered to a new file only when the file really looks like it. */
class ForgottenMatcherTest {

    private fun fp(hash: String, size: Long = 900L, mtime: Long = 5_000L) = FileFingerprint(size, mtime, hash)
    private fun forgotten(key: String, name: String = "a.ogg", print: FileFingerprint? = null, size: Long? = 900L, mtime: Long = 5_000L) =
        Forgotten(key, name, size, mtime, print?.encode(), 1L)
    private fun listed(name: String, size: Long = 900L, mtime: Long = 5_000L) = Listed(name, "content://dev/$name", size, mtime)

    @Test
    fun `a matching fingerprint offers the forgotten call to the new file`() {
        val m = ForgottenMatcher.match(listOf(forgotten("k1", print = fp("h"))), listOf(listed("Dana.ogg"))) { fp("h") }
        assertEquals(listOf("k1" to "Dana.ogg"), m.map { it.forgotten.key to it.to.name })
    }

    @Test
    fun `a different fingerprint offers nothing, even for the same name`() {
        assertTrue(ForgottenMatcher.match(listOf(forgotten("k1", print = fp("h"))), listOf(listed("a.ogg"))) { fp("other") }.isEmpty())
    }

    @Test
    fun `without a fingerprint, size, container and time within two seconds decide`() {
        val rec = forgotten("k1", size = 900L, mtime = 5_000L)
        assertEquals(1, ForgottenMatcher.match(listOf(rec), listOf(listed("b.ogg", mtime = 6_900L))) { null }.size)
        assertTrue(ForgottenMatcher.match(listOf(rec), listOf(listed("b.ogg", mtime = 7_100L))) { null }.isEmpty())
        assertTrue(ForgottenMatcher.match(listOf(rec), listOf(listed("b.m4a"))) { null }.isEmpty())
        assertTrue(ForgottenMatcher.match(listOf(rec), listOf(listed("b.ogg", size = 901L))) { null }.isEmpty())
    }

    @Test
    fun `a call is never offered to two files, nor two calls to one file`() {
        val two = ForgottenMatcher.match(listOf(forgotten("k1", print = fp("h"))), listOf(listed("x.ogg"), listed("y.ogg"))) { fp("h") }
        assertTrue(two.isEmpty())
        val shared = ForgottenMatcher.match(listOf(forgotten("k1", print = fp("h")), forgotten("k2", print = fp("h"))), listOf(listed("x.ogg"))) { fp("h") }
        assertTrue(shared.isEmpty())
    }
}
