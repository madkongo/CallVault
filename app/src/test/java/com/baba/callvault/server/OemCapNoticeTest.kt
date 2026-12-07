/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #533 GP-M3: the recorder's own spent-cap notice. */
class OemCapNoticeTest {

    @Test
    fun `the post command passes each word as its own argument, so no text can become a flag or a second command`() {
        val cmd = OemCapNotice.command("Title -S evil", "text; rm -rf /")
        assertArrayEquals(arrayOf("/system/bin/cmd", "notification", "post", "-t", "Title -S evil", "cv_oem_cap", "text; rm -rf /"), cmd)
    }

    @Test
    fun `the app's registered text is accepted only in its exact shape`() {
        OemCapNotice.forgetForTest()
        assertEquals("ok", OemCapNotice.register("Title\u0001Body"))
        assertEquals("bad", OemCapNotice.register(null))
        assertEquals("bad", OemCapNotice.register("no separator"))
        assertEquals("bad", OemCapNotice.register("\u0001only body"))
        assertEquals("bad", OemCapNotice.register("only title\u0001"))
        assertEquals("bad", OemCapNotice.register("T\u0001" + "x".repeat(601)))
    }

    @Test
    fun `the dump answers the fact and the registration, and nothing else`() {
        IdleDeathReturn.forgetForTest()
        OemCapNotice.forgetForTest()
        assertEquals("ok", OemCapNotice.answer(com.baba.callvault.system.health.OemReturnFact.CAP_TEXT_KEY, "T\u0001B", 0L, 0L))
        val fact = OemCapNotice.answer(com.baba.callvault.system.health.OemReturnFact.DUMP_KEY, null, 1_000L, 2_000L)
        assertEquals("oem_return returns24=0 capped=0 last_return_age_s=-1 process_age_s=2", fact)
        assertEquals(null, OemCapNotice.answer("other", null, 0L, 0L))
    }
}
