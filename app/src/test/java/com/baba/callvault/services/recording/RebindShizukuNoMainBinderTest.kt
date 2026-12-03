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

/**
 * BabApps #506: `rebindShizuku` runs on the keep-alive's watchdog handler, which is the MAIN looper. A hung Shizuku server blocked it
 * there. The status read now happens only inside the worker thread the rebind starts. A structural test (the service cannot be
 * constructed with a hung binder in a unit test); the behaviour of the read itself is ShizukuStatusSafeTest. The body is cut by brace
 * matching, not by a fixed window.
 */
class RebindShizukuNoMainBinderTest {

    private fun source(): String {
        val f = listOf("app/src/main/java", "src/main/java").map { File("$it/com/baba/callvault/services/recording/DaemonKeepAliveService.kt") }.first { it.exists() }
        return f.readText()
    }

    private fun bodyOf(text: String, signature: String): String {
        val start = text.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val open = text.indexOf('{', text.indexOf(')', start))
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return text.substring(open, i + 1) } }
        }
        error("unbalanced braces")
    }

    @Test
    fun `rebindShizuku reads Shizuku's status only inside its worker thread`() {
        val body = bodyOf(source(), "private fun rebindShizuku(")
        val worker = body.indexOf("Thread {")
        assertTrue("no worker thread", worker > 0)
        val read = body.indexOf("shizukuStatus(")
        assertTrue("the status read is gone", read >= 0)
        assertTrue("the status is read on the calling (main looper) thread, before the worker starts", read > worker)
    }

    @Test
    fun `the rebind body has no direct Shizuku binder call at all`() {
        val body = bodyOf(source(), "private fun rebindShizuku(")
        listOf("Shizuku.pingBinder", "Shizuku.checkSelfPermission", "ShizukuBackend.isRunning", "ShizukuBackend.hasPermission").forEach {
            assertTrue("rebindShizuku calls $it", !body.contains(it))
        }
    }
}
