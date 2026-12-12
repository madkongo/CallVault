/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.guards.GuardKit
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

    /** The block that starts at [startMarker] (its first `{`), by bracket matching, so a longer function never moves a call out of reach. */
    private fun body(startMarker: String): String {
        val a = src.indexOf(startMarker)
        assertTrue("missing $startMarker", a >= 0)
        return GuardKit.blockFrom(src, a)
    }

    /** From [startMarker] to the end of the block that holds it. */
    private fun rest(startMarker: String): String {
        val a = src.indexOf(startMarker)
        assertTrue("missing $startMarker", a >= 0)
        return GuardKit.restOfBlock(src, a)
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
        val b = rest("// Cleared only in the finally, after the flag write")
        assertTrue(b.contains("!usesAdb()"))
        assertTrue(b.contains("AdbShell.userOffPending.clear()"))
    }

    @Test
    fun `the runnable clears the pending marker only in a finally, after the flag write`() {
        val run = rest("// Cleared only in the finally, after the flag write")
        val fin = run.indexOf("} finally {")
        val write = run.indexOf("ledger.setWish(newWish") // the wish is the flag now (BabApps #434)
        val clear = run.indexOf("userOffPending.clear()", fin)
        assertTrue("the finally is missing", fin >= 0)
        assertTrue("the flag write must come before the finally", write in 0 until fin)
        assertTrue("clear must sit in the finally", clear > fin)
    }

    @Test fun `the keep-alive's watcher flag is volatile, it is read on the watch and tick threads`() {
        assertTrue(read("DaemonKeepAliveService.kt").contains("@Volatile private var watchersForAdb"))
    }
}
