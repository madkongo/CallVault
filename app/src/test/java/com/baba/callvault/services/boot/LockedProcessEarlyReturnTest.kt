/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-019 (design W3-G07 §4.1, L3): in the locked-boot process the application class returns before it starts anything of the app, and
 * so before every call that reads credential-encrypted storage (the always-on log, G04-A's WD ledger and refusal latch, the keep-alive hooks).
 * The block is cut out by brace matching, never by a fixed window; the order is read from the code, not from a comment.
 */
class LockedProcessEarlyReturnTest {
    private fun onCreateBody(): String {
        val src = GuardKit.clean(File("src/main/java/com/baba/callvault/CallVaultApplication.kt").readText()).masked
        val at = src.indexOf("override fun onCreate()")
        assertTrue("onCreate not found", at >= 0)
        val open = src.indexOf('{', at)
        var depth = 0
        for (i in open until src.length) {
            if (src[i] == '{') depth++
            if (src[i] == '}' && --depth == 0) return src.substring(open, i + 1)
        }
        error("unbalanced braces in onCreate")
    }

    @Test fun `the locked-boot return sits before every start of the app, the log and G04-A's attaches`() {
        val body = onCreateBody()
        val ret = body.indexOf("LockedBootNotice.isLockedBootProcess(")
        assertTrue("the early return is missing", ret >= 0)
        assertTrue("it must be a return", body.substring(ret, body.indexOf('\n', ret)).contains("return"))
        for (later in listOf("AppLogger.init(", "WdLedger.attach(", "WirelessDebuggingRefusalLatch.attach(", "LockedBootMirror.write(", "LockedBootNotice.cancel(")) {
            val at = body.indexOf(later)
            assertTrue("$later not found in onCreate", at >= 0)
            assertTrue("$later must come after the locked-boot return", at > ret)
        }
        // Nothing but the restart-process return and the super call comes before it.
        val before = body.substring(0, ret).lines().map { it.trim() }.filter { it.isNotEmpty() && it != "{" }
        assertTrue("code before the locked-boot return: $before", before.none { it.contains("init(") || it.contains("attach(") || it.contains("AppPreferences") })
    }

    @Test fun `the process is recognised by its suffix only`() {
        assertTrue(LockedBootNotice.isLockedBootProcess("com.baba.callvault:lockedboot"))
        assertFalse(LockedBootNotice.isLockedBootProcess("com.baba.callvault"))
        assertFalse(LockedBootNotice.isLockedBootProcess("com.baba.callvault:drive"))
        assertFalse(LockedBootNotice.isLockedBootProcess(null))
        assertEquals(":lockedboot", LockedBootNotice.PROCESS_SUFFIX)
    }

    @Test fun `the receiver is declared direct-boot aware in its own process, and nothing else in the manifest is`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val at = manifest.indexOf("android:name=\".services.boot.LockedBootNotice\"")
        val tag = manifest.substring(manifest.lastIndexOf('<', at), manifest.indexOf('>', at))
        assertTrue(tag, tag.contains("android:directBootAware=\"true\"") && tag.contains("android:process=\":lockedboot\""))
        assertEquals("only the locked-boot receiver may run before the unlock", 1, Regex("android:directBootAware=\"true\"").findAll(manifest).count())
    }
}
