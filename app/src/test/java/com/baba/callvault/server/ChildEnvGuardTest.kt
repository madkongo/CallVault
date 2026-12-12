/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G13 §16.3 (source scan): every child process the recorder starts goes through [ChildEnv], so the launch secret and certificate never reach it.
 * A `ProcessBuilder(` or `Runtime.getRuntime().exec` under server/ that does not name ChildEnv on its line is a violation; the sample must trip.
 */
class ChildEnvGuardTest {

    private fun violations(source: String): List<String> = source.lines().withIndex()
        .filter { (_, line) -> (line.contains("ProcessBuilder(") || line.contains("Runtime.getRuntime().exec")) && !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") }
        .filter { (_, line) -> !line.contains("ChildEnv.") }
        .map { (i, line) -> "line ${i + 1}: ${line.trim()}" }

    @Test fun `the sample that skips ChildEnv trips the guard`() {
        assertEquals(1, violations("val p = ProcessBuilder(\"sh\").start()").size)
        assertEquals(1, violations("Runtime.getRuntime().exec(arrayOf(\"x\"))").size)
        assertTrue(violations("val p = ChildEnv.of(ProcessBuilder(\"sh\")).start()").isEmpty())
    }

    @Test fun `no process under server is started outside ChildEnv`() {
        val dir = File(GuardKit.mainRoot, "server")
        val found = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> violations(f.readText()).map { "${f.name}: $it" } }.toList()
        assertTrue("children without ChildEnv: $found", found.isEmpty())
    }
}
