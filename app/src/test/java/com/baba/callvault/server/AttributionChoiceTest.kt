/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.AttributionChoice.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** G02-D §5: the Android 12 attribution source is reflected, and falls back to the public builder; never a lint ignore. */
class AttributionChoiceTest {

    private fun choose(
        tiramisu: Boolean = false, force: Boolean = false,
        direct: () -> String = { "direct" }, reflected: () -> String? = { "reflected" },
        hasPackage: (String) -> Boolean = { true }, builder: () -> String = { "builder" },
    ) = AttributionChoice.choose(tiramisu, force, direct, reflected, hasPackage, builder)

    @Test fun `android 13 and later uses the public call`() {
        val c = choose(tiramisu = true)
        assertEquals(Path.DIRECT, c.path); assertEquals("direct", c.source)
    }

    @Test fun `android 12 uses the reflected hidden method when it carries a package`() {
        assertEquals(Path.REFLECTED, choose().path)
    }

    @Test fun `android 12 falls back to the builder when the method is missing`() {
        val c = choose(reflected = { throw NoSuchMethodException("myAttributionSource") })
        assertEquals(Path.BUILDER, c.path); assertEquals("builder", c.source)
    }

    @Test fun `android 12 falls back to the builder when the reflected source has no package`() {
        assertEquals(Path.BUILDER, choose(hasPackage = { false }).path)
    }

    @Test fun `android 12 falls back to the builder when the reflected call returns null`() {
        assertEquals(Path.BUILDER, choose(reflected = { null }).path)
    }

    @Test fun `the debug fault forces the builder on every level and never calls the hidden method`() {
        var reflectedCalls = 0
        val c = choose(tiramisu = true, force = true, reflected = { reflectedCalls++; "x" })
        assertEquals(Path.BUILDER, c.path); assertEquals(0, reflectedCalls)
    }

    @Test fun `when the builder also fails the failure is raised and not hidden`() {
        try {
            choose(reflected = { null }, builder = { throw IllegalStateException("no builder") })
            fail("must throw")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("no builder"))
        }
    }
}
