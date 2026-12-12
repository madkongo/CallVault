/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.A11yUidKeeper
import com.baba.callvault.server.A11yWord
import com.baba.callvault.utils.LogRedaction
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 rc3 finding: `after=[10320 2000]` reached the report as `after=[[PHONE_REDACTED]]`. A uid list must survive the redactor. */
class A11yUidListRedactionTest {
    private fun set(before: List<Int>, after: List<Int>): String = SafeLine.of(
        V.RT_A11Y_LIST, Arg.code(A11yWord.SET), Arg.code(A11yWord.CALL_START), A11yUidKeeper.uids(before), Arg.flag(true), A11yUidKeeper.uids(after), Arg.code(A11yWord.ON),
    ).render()

    @Test fun `one, two and three uids survive the full redaction`() {
        listOf(
            listOf(10320) to listOf(10320, 2000),
            listOf(10320, 10417) to listOf(10320, 10417, 2000),
            listOf(10320, 10417, 10500) to listOf(10320, 10417, 10500, 2000),
            listOf(2000) to listOf(2000),
        ).forEach { (b, a) ->
            val line = set(b, a)
            val out = LogRedaction.redact(line, "salt")
            assertFalse(out, out.contains("PHONE_REDACTED"))
            assertEquals(line, out)
            for (u in a) assertTrue(out, out.contains("u$u"))
        }
    }

    @Test fun `a uid list is never space-separated digits`() {
        assertEquals("u10320,u2000", A11yUidKeeper.uids(listOf(10320, 2000)).render())
        assertEquals("", A11yUidKeeper.uids(emptyList()).render())
    }

    @Test fun `the rendered line reads back typed`() {
        val line = set(listOf(10320, 10417), listOf(10320, 10417, 2000))
        assertEquals(line, A11yHealthText.parse(line)?.render())
        val empty = set(emptyList(), emptyList())
        assertEquals(empty, A11yHealthText.parse(empty)?.render())
    }

    @Test fun `a real phone number is still redacted`() {
        assertTrue(LogRedaction.redact("call from 0521234567 ended", "salt").contains("PHONE_REDACTED"))
    }
}
