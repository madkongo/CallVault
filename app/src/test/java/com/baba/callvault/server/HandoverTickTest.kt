/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** W5 G04-D2 §2.3: the keep-alive tick retries a kept stale recorder's hand-over, only while none is held. */
class HandoverTickTest {
    @Test fun `a pass runs only with a kept handle and no held recorder`() {
        assertTrue(SideloadHandoverWiring.tickShouldRun(hasHandle = true, recorderHeld = false))
        assertFalse(SideloadHandoverWiring.tickShouldRun(hasHandle = false, recorderHeld = false))
        assertFalse(SideloadHandoverWiring.tickShouldRun(hasHandle = true, recorderHeld = true))
        assertFalse(SideloadHandoverWiring.tickShouldRun(hasHandle = false, recorderHeld = true))
    }

    @Test fun `the watchdog tick itself calls the hand-over trigger, behind the ADB-mode check`() {
        val text = listOf("app/src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt", "src/main/java/com/baba/callvault/services/recording/DaemonKeepAliveService.kt")
            .map { File(it) }.first { it.exists() }.readText()
        val at = text.indexOf("private val watchdog = object : Runnable")
        assertTrue("the watchdog runnable exists", at >= 0)
        var depth = 0
        var i = text.indexOf('{', at)
        val start = i
        while (i < text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') { depth--; if (depth == 0) break }
            i++
        }
        val block = text.substring(start, i + 1)
        assertTrue("the tick posts the hand-over trigger", Regex("""if \(usesAdb\(\)\) [\w.]*SideloadHandoverWiring\.onKeepAliveTick\(applicationContext, alive\)""").containsMatchIn(block))
    }

    @Test fun `the tick entry point reads no binder of its own, the tick passes its own liveness reading in`() {
        val text = listOf("app/src/main/java/com/baba/callvault/server/SideloadHandoverWiring.kt", "src/main/java/com/baba/callvault/server/SideloadHandoverWiring.kt")
            .map { File(it) }.first { it.exists() }.readText()
        val at = text.indexOf("fun onKeepAliveTick(")
        assertTrue(at >= 0)
        var depth = 0
        var i = text.indexOf('{', at)
        val start = i
        while (i < text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}') { depth--; if (depth == 0) break }
            i++
        }
        val block = text.substring(start, i + 1)
        assertTrue("no binder transaction on the main looper", !block.contains("pingBinder"))
        assertTrue("it checks for a kept handle before anything else", block.contains("hasHandle()"))
    }
}
