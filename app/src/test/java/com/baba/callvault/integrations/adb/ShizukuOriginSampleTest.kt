/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** When the origin is read at all (W3-G13 §4.3, sample step 1): not for a root server, not during a call. */
class ShizukuOriginSampleTest {

    private val dir = "/data/app/~~A==/moe.shizuku.privileged.api-B=="
    private val proven = ShizukuOrigin.Proven(dir)

    @Test
    fun `a root server is not read and is told as root`() {
        var read = false
        val o = ShizukuOriginSample.sample({ 0 }, { null }, { listOf(dir) }) { read = true; proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.ROOT_SERVER), o)
        assertFalse(read)
    }

    @Test
    fun `a call or recording up skips the read`() {
        for (block in CallBlock.values().filter { it != CallBlock.UNREADABLE }) {
            var read = false
            val o = ShizukuOriginSample.sample({ 2000 }, { block }, { listOf(dir) }) { read = true; proven }
            assertEquals("for $block", ShizukuOrigin.Unknown(OriginWhy.CALL), o)
            assertFalse("for $block", read)
        }
    }

    @Test
    fun `a call up is judged before any binder call to Shizuku for its uid`() {
        // M1: a ringing call must never wait on Shizuku.getUid (a binder call capped at 1.5 s).
        var uidAsked = false
        val o = ShizukuOriginSample.sample({ uidAsked = true; 2000 }, { CallBlock.CALL_UP }, { listOf(dir) }) { proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL), o)
        assertFalse(uidAsked)
    }

    @Test
    fun `an unreadable call state is told as unreadable, not as a call that is up`() {
        var uidAsked = false
        val o = ShizukuOriginSample.sample({ uidAsked = true; 2000 }, { CallBlock.UNREADABLE }, { listOf(dir) }) { proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL_UNREADABLE), o)
        assertFalse(uidAsked)
    }

    @Test
    fun `a call state read that throws is unreadable and reads nothing`() {
        var read = false
        val o = ShizukuOriginSample.sample({ 2000 }, { throw IllegalStateException("x") }, { listOf(dir) }) { read = true; proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL_UNREADABLE), o)
        assertFalse(read)
    }

    @Test
    fun `a shell-uid server is read over the candidate dirs`() {
        var asked: List<String>? = null
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { listOf(dir) }) { asked = it; proven }
        assertEquals(proven, o)
        assertEquals(listOf(dir), asked)
    }

    @Test
    fun `an unreadable uid is read anyway, with the cap`() {
        var read = false
        val o = ShizukuOriginSample.sample({ null }, { null }, { listOf(dir) }) { read = true; proven }
        assertEquals(proven, o)
        assertEquals(true, read)
    }

    @Test
    fun `no candidate dirs is unproven without a read`() {
        var read = false
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { emptyList() }) { read = true; proven }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES), o)
        assertFalse(read)
    }

    @Test
    fun `candidate dirs that cannot be listed are unknown, not proven`() {
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { throw SecurityException("x") }) { proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), o)
    }

    @Test
    fun `a read that throws is unknown`() {
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { listOf(dir) }) { throw IllegalStateException("x") }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), o)
    }

    @Test
    fun `merging two origins proves only the same dir twice`() {
        val other = ShizukuOrigin.Proven("/data/app/~~C==/fork-D==")
        assertEquals(proven, ShizukuOrigin.merge(proven, proven))
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS), ShizukuOrigin.merge(proven, other))
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL), ShizukuOrigin.merge(proven, ShizukuOrigin.Unknown(OriginWhy.CALL)))
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuOrigin.merge(ShizukuOrigin.Unknown(OriginWhy.CALL), ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)))
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL), ShizukuOrigin.merge(proven, ShizukuOrigin.Unknown(OriginWhy.CALL)))
    }
}
