/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 (design §3.8 step 3; security R4; brief correction 2): every salted key we log is `k:` + exactly 16 lowercase
 * hex with at least one a-f letter, so the redactor's protected span always recognises it; the input is never printed.
 */
class SaltedKeyTest {

    private val form = Regex("k:[0-9a-f]{16}")

    private companion object {
        const val SALT = "0123456789abcdef0123456789abcdef"
    }

    @Test
    fun theOutputAlwaysHasTheFixedFormWithALetter() {
        listOf("", "a", "0544557278", "0123456789abcdef", "0000000000000000", "DEADBEEF", "Dana Cohen", "1".repeat(64))
            .forEach { input ->
                val out = SaltedKey.render(input, SALT)
                assertTrue("$input -> $out", form.matches(out))
                assertTrue("$input -> $out", out.drop(2).any { it in 'a'..'f' })
            }
    }

    @Test
    fun theInputIsNeverPrinted() {
        listOf("0123456789abcdef", "fedcba9876543210", "0544557278", "abcdefabcdefabcd").forEach { input ->
            assertFalse(input, SaltedKey.render(input, SALT).contains(input))
        }
    }

    @Test
    fun theOutputIsStableAndTellsInputsApart() {
        assertEquals(SaltedKey.render("x", SALT), SaltedKey.render("x", SALT))
        assertNotEquals(SaltedKey.render("x", SALT), SaltedKey.render("y", SALT))
    }

    @Test
    fun theRenderedKeySurvivesTheRedactor() {
        listOf("a", "b", "0544557278", "tree").forEach {
            val line = "folder ${SaltedKey.render(it, SALT)} ok"
            assertEquals(line, Redaction.clean(line, Redaction.Target.ALWAYS_ON))
        }
    }

    // ---- round 2 (security R2): the key is salted, and there is no unsalted form ----

    @Test
    fun theSameValueUnderAnotherSaltIsAnotherKey() {
        assertNotEquals(SaltedKey.render("aa:bb:cc:dd:ee:ff", SALT), SaltedKey.render("aa:bb:cc:dd:ee:ff", "fedcba9876543210"))
    }

    @Test
    fun withoutASaltNoKeyIsProduced() {
        assertEquals("k:?", SaltedKey.render("aa:bb:cc:dd:ee:ff", ""))
        assertEquals("k:?", SaltedKey.render("aa:bb:cc:dd:ee:ff", "   "))
    }

    @Test
    fun thereIsNoUnsaltedOverload() {
        val renders = SaltedKey::class.java.declaredMethods.filter { it.name == "render" }
        assertEquals(listOf(2), renders.map { it.parameterCount })
    }
}
