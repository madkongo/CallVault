/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #579 D6 (F3, F14): what the parser adds per call, without changing which lines it reads. */
class TelecomCallsOngoingTest {

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader?.getResource("g03a-fixtures/$name.txt")) { "missing fixture $name" }.readText()

    private fun calls(dump: String) = (TelecomCalls.parse(dump).result as TelecomCalls.Result.Read).calls

    @Test
    fun `the measured self-managed lines read as self-managed, a carrier line with an empty prop list does not, a line with no prop word is unknown`() {
        assertEquals(true, calls(fixture("cv-a17-telecom")).single().selfManaged)
        assertEquals(true, calls(fixture("cv-a14-telecom")).single().selfManaged)
        val carrier = "  mCalls:\n    [Call id=TC@1, state=ACTIVE, tpac=ComponentInfo{com.android.phone/x}, 1, UserHandle{0}, cap=[ hld], prop=[]]\n"
        assertEquals(false, calls(carrier).single().selfManaged)
        val bare = "  mCalls:\n    [Call id=TC@1, state=ACTIVE, tpac=ComponentInfo{com.x/y}, 1]\n"
        assertEquals(null, calls(bare).single().selfManaged)
    }

    @Test
    fun `only the ONGOING states the gate counts are ongoing`() {
        for (s in listOf("DIALING", "PULLING", "ACTIVE", "ON_HOLD", "RINGING", "SIMULATED_RINGING", "ANSWERED")) {
            assertTrue(s, TelecomCalls.Call("p", s).ongoing)
        }
        for (s in listOf("NEW", "CONNECTING", "SELECT_PHONE_ACCOUNT", "AUDIO_PROCESSING")) {
            assertFalse(s, TelecomCalls.Call("p", s).ongoing)
        }
    }
}
