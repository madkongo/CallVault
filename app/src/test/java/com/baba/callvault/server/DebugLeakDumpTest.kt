/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DebugLeakDumpTest {
    @Test
    fun a_release_build_never_leaks_anything() {
        var ran = false
        assertNull(DebugLeakDump.handle(DebugLeakDump.KEY, isDebugBuild = false) { ran = true; "leaked" })
        assertEquals(false, ran)
    }

    @Test
    fun a_debug_build_leaks_on_its_own_key_only() {
        assertEquals("leaked", DebugLeakDump.handle(DebugLeakDump.KEY, isDebugBuild = true) { "leaked" })
        var ran = false
        assertNull(DebugLeakDump.handle("appops_mic", isDebugBuild = true) { ran = true; "leaked" })
        assertEquals(false, ran)
    }

    @Test
    fun a_leak_that_throws_is_reported_not_propagated() {
        val out = DebugLeakDump.handle(DebugLeakDump.KEY, isDebugBuild = true) { error("no mic") }
        assertEquals(true, out!!.startsWith("leak failed"))
    }

    @Test
    fun the_stopped_variant_asks_the_leak_to_stop_its_op_and_only_in_a_debug_build() {
        var asked: Boolean? = null
        assertNull(DebugLeakDump.handle(DebugLeakDump.KEY_STOPPED, isDebugBuild = false) { asked = it; "leaked" })
        assertNull(asked)
        assertEquals("leaked", DebugLeakDump.handle(DebugLeakDump.KEY_STOPPED, isDebugBuild = true) { asked = it; "leaked" })
        assertEquals(true, asked)
        DebugLeakDump.handle(DebugLeakDump.KEY, isDebugBuild = true) { asked = it; "leaked" }
        assertEquals(false, asked)
    }
}
