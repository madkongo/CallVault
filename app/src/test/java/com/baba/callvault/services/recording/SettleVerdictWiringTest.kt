/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** C99 review: the settle runnable is wired to every place that must cancel it (source-level, like KeepAliveAdbGuardTest). */
class SettleVerdictWiringTest {
    private fun read(name: String): String = listOf(
        "src/main/java/com/baba/callvault/services/recording/$name",
        "app/src/main/java/com/baba/callvault/services/recording/$name",
    ).map(::File).first { it.exists() }.readText()

    // The change handler and the settle step moved out of the service (G04-A0); the three files are read as one.
    private val src: String = read("DaemonKeepAliveService.kt") + "\n" + read("WdChangeHandler.kt") + "\n" + read("WdOffSettler.kt")

    private fun body(startMarker: String): String {
        val a = src.indexOf(startMarker)
        assertTrue("missing $startMarker", a >= 0)
        return src.substring(a, minOf(src.length, a + 8000))
    }

    @Test
    fun `unregistering the watchers cancels the pending verdict and the pending flag`() {
        val b = body("private fun unregisterAdbWatchers()")
        assertTrue(b.contains("removeCallbacks(wdOffSettler)"))
        assertTrue(b.contains("AdbShell.userOffPending.clear()"))
    }

    @Test
    fun `switching on cancels the pending verdict and the pending flag`() {
        val b = body("if (on) {")
        assertTrue(b.contains("removeCallbacks(settler)"))
        assertTrue(b.contains("AdbShell.userOffPending.clear()"))
    }

    @Test
    fun `the USER and UNKNOWN branch starts the pending flag with a fresh Wi-Fi read`() {
        val b = body("WirelessDebuggingOffCause.USER, WirelessDebuggingOffCause.UNKNOWN -> {")
        assertTrue(b.contains("AdbShell.userOffPending.start("))
        assertTrue(b.contains("pendingOffWifiIdentity = WifiIdentity.of(applicationContext)"))
    }

    @Test
    fun `the runnable bails out when the mode no longer uses ADB and clears the flag when done`() {
        val b = body("// Cleared only in the finally, after the flag write")
        assertTrue(b.contains("!usesAdb()"))
        assertTrue(b.contains("AdbShell.userOffPending.clear()"))
    }

    @Test
    fun `the runnable clears the pending marker only in a finally, after the flag write`() {
        val a = src.indexOf("// Cleared only in the finally, after the flag write")
        val b = src.indexOf("userOffPending.clear()", a)
        val fin = src.indexOf("} finally {", a)
        val write = src.indexOf("ledger.setWish(newWish", a) // the wish is the flag now (BabApps #434)
        assertTrue(fin in 0..(a + 7000) && write in a until fin)
        assertTrue("clear must sit in the finally", b > fin)
    }

    @Test fun `the keep-alive's watcher flag is volatile, it is read on the watch and tick threads`() {
        assertTrue(read("DaemonKeepAliveService.kt").contains("@Volatile private var watchersForAdb"))
    }
}
