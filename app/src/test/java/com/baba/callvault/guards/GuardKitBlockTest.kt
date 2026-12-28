/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #477: the block helpers that replace fixed character windows in the source-text tests. */
class GuardKitBlockTest {

    private val src = """
        class A {
            fun first() { setup(); /* tick() */ filler() }
            fun target(x: Int) {
                // later() only in a comment
                if (x > 0) { inner("a } brace in a string") }
                marker()
                ${"    filler()\n".repeat(900)}
                tail()
            }
            fun last() { after() }
        }
    """.trimIndent()

    @Test
    fun `a block is the whole function however long it grew`() {
        val block = GuardKit.blockFrom(src, src.indexOf("fun target("))
        assertTrue(block.startsWith("{") && block.endsWith("}"))
        assertTrue(block.contains("inner("))
        assertTrue("a call at the end of a long function is inside the block", block.contains("tail()"))
        assertFalse("the next function is outside", block.contains("after()"))
        assertTrue("a brace inside a string does not close the block", block.contains("a } brace in a string"))
    }

    @Test
    fun `a call that is only mentioned in a comment is not in the block`() {
        assertFalse(GuardKit.blockFrom(src, src.indexOf("fun target(")).contains("later()"))
        assertFalse(GuardKit.blockFrom(src, src.indexOf("fun first(")).contains("tick()"))
    }

    @Test
    fun `the parenthesised form takes a call's arguments`() {
        val call = GuardKit.blockFrom("reg(one, two(3)) ; other()", 0, '(')
        assertEquals("(one, two(3))", call)
    }

    @Test
    fun `the rest of a block starts at the marker and stops at the end of its function`() {
        val rest = GuardKit.restOfBlock(src, src.indexOf("marker()"))
        assertTrue(rest.startsWith("marker()"))
        assertTrue(rest.contains("tail()"))
        assertFalse(rest.contains("inner("))
        assertFalse(rest.contains("after()"))
    }

    @Test
    fun `the enclosing block of a marker inside an inner block is the inner block`() {
        val (_, block) = GuardKit.enclosingBlock(src, src.indexOf("inner("))
        assertTrue(block.contains("inner("))
        assertFalse(block.contains("marker()"))
    }

    @Test
    fun `the block holding two markers is the smallest one around both`() {
        val text = "class A { fun f() { if (a) { first() } ; if (b) { second() } ; tailOfF() } fun g() { outside() } }"
        val both = GuardKit.blockHolding(text, text.indexOf("first()"), text.indexOf("second()"))
        assertTrue(both.contains("first()") && both.contains("second()") && both.contains("tailOfF()"))
        assertFalse(both.contains("outside()"))
        val one = GuardKit.blockHolding(text, text.indexOf("first()"), text.indexOf("first()"))
        assertFalse(one.contains("second()"))
    }

    @Test
    fun `a missing marker or an unclosed block fails loudly instead of shrinking the window`() {
        assertFails { GuardKit.blockFrom(src, src.indexOf("no such marker")) }
        assertFails { GuardKit.blockFrom("fun f() { never closes", 0) }
        assertFails { GuardKit.enclosingBlock("top level only", 3) }
    }

    private fun assertFails(block: () -> Unit) {
        val failed = try { block(); false } catch (_: IllegalArgumentException) { true } catch (_: IllegalStateException) { true }
        assertTrue("expected a failure", failed)
    }
}
