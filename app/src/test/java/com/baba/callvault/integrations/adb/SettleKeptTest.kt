/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.DebugFaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G06-C (#281, D1): the 2.5 s pause after a new ADB connection is KEPT. Only a debug build's fault can change it, for measuring;
 * a release build cannot, and every connect path still goes through the one function.
 */
class SettleKeptTest {

    @Test
    fun `the shipped pause is 2500 ms`() {
        assertEquals(2_500L, ConnectSettle.DEFAULT_MS)
    }

    @Test
    fun `with no fault the pause is the shipped one`() {
        assertEquals(2_500L, ConnectSettle.ms(DebugFaults.NONE))
        assertEquals(2_500L, ConnectSettle.ms(DebugFaults.parse("enc_slow_eos=8000", debug = true)))
    }

    @Test
    fun `a debug build's connect_settle_ms replaces the pause`() {
        assertEquals(800L, ConnectSettle.ms(DebugFaults.parse("connect_settle_ms=800", debug = true)))
        assertEquals(0L, ConnectSettle.ms(DebugFaults.parse("connect_settle_ms=0", debug = true)))
    }

    @Test
    fun `a release build ignores the fault whatever the property says`() {
        val faults = DebugFaults.parse("connect_settle_ms=800", debug = false)
        assertFalse(faults.has(DebugFaults.Fault.CONNECT_SETTLE_MS))
        assertEquals(2_500L, ConnectSettle.ms(faults))
    }

    @Test
    fun `every connect path sleeps through the one function and none keeps a fixed number`() {
        val src = File(File(System.getProperty("user.dir")), "src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt").readText()
        assertFalse("a fixed settle is back", src.contains("CONNECT_SETTLE_MS"))
        assertFalse(Regex("""Thread\.sleep\(\s*2_?500""").containsMatchIn(src))
        assertEquals("the three connect paths: new connection, Wireless debugging, the port connect", 3, Regex("""Thread\.sleep\(settleMs\(\)\)""").findAll(src).count())
        assertTrue(src.contains("ConnectSettle.ms("))
    }
}
