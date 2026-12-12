/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionAsserts.always
import com.baba.callvault.utils.RedactionAsserts.export
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 step 6 (design §3.8; security H1, R2-1, R3): any throw anywhere in the redactor withholds the line. Only the
 * keys from the checked-in known-key list pass, anything else is `<key>`, and nothing else of the line is written.
 */
class RedactionFailClosedTest {

    @After
    fun clearHook() {
        Redaction.faultHook = null
    }

    @Test
    fun aForcedExceptionWithholdsTheLineWithKnownKeysOnly() {
        Redaction.faultHook = { _, _ -> throw IllegalStateException("boom") }
        val out = always("size=12 Dana=0544557278 0544557278=3 hello")
        assertEquals("[line withheld: redactor error IllegalStateException] keys=size,<key>,<key>", out)
        assertEquals(out, export("size=12 Dana=0544557278 0544557278=3 hello"))
    }

    @Test
    fun aForcedErrorAlsoWithholdsTheLine() {
        Redaction.faultHook = { _, _ -> throw StackOverflowError() }
        assertEquals("[line withheld: redactor error StackOverflowError] keys=", always("from 0544557278"))
    }

    @Test
    fun atMostSixteenKeysAndLongKeysBecomeThePlaceholder() {
        Redaction.faultHook = { _, _ -> throw IllegalArgumentException() }
        val line = (1..20).joinToString(" ") { "size=$it" } + " " + "a".repeat(40) + "=1"
        val keys = always(line).substringAfter("keys=").split(',')
        assertEquals(16, keys.size)
        val long = always("a".repeat(33) + "=1 size=2").substringAfter("keys=")
        assertEquals("<key>,size", long)
    }

    @Test
    fun onlyTheFaultingLineOfAMultiLineTextIsWithheld() {
        Redaction.faultHook = { _, line -> if (line.contains("BOOM")) throw IllegalStateException() }
        val out = export("first ok\nBOOM 0544557278\nlast ok")
        assertEquals("first ok\n[line withheld: redactor error IllegalStateException] keys=\nlast ok", out)
    }

    @Test
    fun theHookSeesEveryStage() {
        val stages = mutableListOf<String>()
        Redaction.faultHook = { stage, _ -> stages += stage }
        always("x")
        assertTrue(stages.toString(), stages.size >= 3)
    }

    @Test
    fun theWithheldFormIsStableUnderASecondPass() {
        Redaction.faultHook = { _, _ -> throw IllegalStateException() }
        val once = always("size=1 Dana=2")
        Redaction.faultHook = null
        assertEquals(once, always(once))
        assertEquals(once, export(once))
    }
}
