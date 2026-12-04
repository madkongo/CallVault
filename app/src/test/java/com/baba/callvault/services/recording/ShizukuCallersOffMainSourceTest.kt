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
 * BabApps #505 r2: structural guards (the service and the call manager cannot be built with a hung binder in a unit test). Function
 * bodies are cut by brace matching, never a fixed window.
 */
class ShizukuCallersOffMainSourceTest {

    private val root = listOf("app/src/main/java", "src/main/java").map { File("$it/com/baba/callvault") }.first { it.exists() }

    private fun text(rel: String) = File(root, rel).readText()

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

    @Test fun `the rebind says a not-started rebind only for a retire, and gives the unused claim back`() {
        val body = bodyOf(text("services/recording/DaemonKeepAliveService.kt"), "private fun rebindShizuku(")
        val report = body.lines().filter { it.contains("reportNotStarted(") && !it.trimStart().startsWith("//") }
        assertTrue("no report line", report.isNotEmpty())
        assertTrue("a plain tick must not write the retire's line: $report", report.all { it.contains("fromRetire") })
        val leave = body.indexOf("leaveUnused()")
        assertTrue("the unused claim is not given back", leave >= 0)
        assertTrue("the claim is given back after the not-ready test, before the worker returns", leave < body.indexOf("return@Thread"))
        assertTrue("a READY rebind must still leave the gate", body.contains("rewarmGate.leave()"))
    }

    @Test fun `the missed-call gap record reads Shizuku off the main thread`() {
        val body = bodyOf(text("services/call/CallSessionManager.kt"), "private fun reportGapIfPrerequisiteMissing(")
        val launch = body.indexOf("Dispatchers.IO")
        assertTrue("the gap record does not move to IO", launch >= 0)
        assertTrue("SetupPrerequisites.missing runs before the move to IO", body.indexOf("SetupPrerequisites.missing(") > launch)
    }

    @Test fun `no code outside the backend asks Shizuku's binder directly`() {
        val allowed = setOf("server/ShizukuBackend.kt", "server/ShizukuStatusRead.kt")
        val banned = listOf("ShizukuBackend.isRunning(", "ShizukuBackend.hasPermission(", "Shizuku.pingBinder(", "Shizuku.checkSelfPermission(")
        val offenders = root.walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.relativeTo(root).path !in allowed }
            .filter { f -> f.readLines().any { line -> !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") && banned.any { line.contains(it) } } }
            .map { it.relativeTo(root).path }.toList()
        assertTrue("these files ask Shizuku's binder without the bounded read: $offenders", offenders.isEmpty())
    }

    @Test fun `Home publishes a status only if no newer recompute began`() {
        val vm = text("ui/viewmodels/HomeViewModel.kt")
        val body = bodyOf(vm, "private suspend fun recomputeStatus(")
        assertTrue(body.contains("incrementAndGet") && body.contains("ticket == statusTicket.get()"))
        assertTrue("a status is published outside the ordered path", !vm.contains("copy(status = statusOffMain())"))
    }
}
