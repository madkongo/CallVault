/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 A1 (BabApps #484): AdbPairingService never logs a pairing code, a host and port together, or a Wi-Fi name. Every statement in the
 * file that writes a line (a log call, the setup journal, the USB debugging events, the timeline) is read, with its whole argument list,
 * and a value that could carry one of the three fails the test. Each rule has a sample that must trip it, and the real file must pass.
 */
class AdbPairingLogProbeTest {

    object Scanner {
        private val SINK = Regex("""\b(AppLogger\.[vdiwe]|SetupLog\.[vdiwe]|UsbDebuggingEvents\.record|TransportTimeline\.event|SwitchLog\.line|CallEndLog\.record)\(""")

        /** The text of every sink call in [src]: from its opening parenthesis to the matching close, so multi-line calls are whole. */
        fun statements(src: String): List<String> {
            val out = ArrayList<String>()
            for (m in SINK.findAll(src)) {
                var depth = 0
                var i = m.range.last
                while (i < src.length) {
                    when (src[i]) {
                        '(' -> depth++
                        ')' -> { depth--; if (depth == 0) break }
                    }
                    i++
                }
                out += src.substring(m.range.first, minOf(i + 1, src.length))
            }
            return out
        }

        /** Why [statement] could carry a code, a host or a Wi-Fi name; an empty list when it cannot. */
        fun problems(statement: String): List<String> {
            val out = ArrayList<String>()
            // The pairing code: the `code` value may be named only by its length.
            if (Regex("""\bcode\b(?!\.length)""").containsMatchIn(stripStrings(statement))) out += "names the pairing code other than by its length"
            // The host: only the literal loopback address may appear, never a variable or a resolved host.
            if (Regex("""\$\{?[A-Za-z_.]*host[A-Za-z_.]*\}?""", RegexOption.IGNORE_CASE).containsMatchIn(statement)) out += "interpolates a host"
            // A Wi-Fi name.
            if (Regex("""\$\{?[A-Za-z_.]*(ssid|wifiName|networkName|bssid)[A-Za-z_.]*\}?""", RegexOption.IGNORE_CASE).containsMatchIn(statement)) out += "interpolates a Wi-Fi name"
            if (Regex("""\b(ssid|bssid)\b""", RegexOption.IGNORE_CASE).containsMatchIn(stripStrings(statement))) out += "names a Wi-Fi name"
            return out
        }

        /** [text] without the contents of its string literals (a word inside a message is not a value). */
        private fun stripStrings(text: String): String = text.replace(Regex(""""(?:[^"\\]|\\.)*""""), "\"\"").let {
            // Keep what is interpolated into a message, `${...}` and `$name`: a value in a message is exactly what is being looked for.
            val bodies = Regex("""\$\{([^}]*)\}""").findAll(text).map { m -> m.groupValues[1] }
            val plain = Regex("""\$([A-Za-z_][A-Za-z0-9_.]*)""").findAll(text).map { m -> m.groupValues[1] }
            (bodies + plain).joinToString(" ") + " " + it
        }
    }

    private val file = listOf(
        "src/main/java/com/baba/callvault/integrations/adb/AdbPairingService.kt",
        "app/src/main/java/com/baba/callvault/integrations/adb/AdbPairingService.kt",
    ).map(::File).first { it.isFile }

    @Test
    fun `the service file is where the test looks for it`() {
        assertTrue(file.absolutePath, file.isFile)
    }

    @Test
    fun `no line the pairing service writes can carry a code, a host or a Wi-Fi name`() {
        val statements = Scanner.statements(file.readText())
        assertTrue("the scan found no log statement at all: ${file.absolutePath}", statements.size >= 15)
        val bad = statements.mapNotNull { st -> Scanner.problems(st).takeIf { it.isNotEmpty() }?.let { "$it: ${st.take(120)}" } }
        assertEquals(bad.joinToString("\n"), 0, bad.size)
    }

    @Test
    fun `the code is named by its length only, and the only address is loopback`() {
        val text = Scanner.statements(file.readText()).joinToString("\n")
        assertTrue(text, text.contains("code.length"))
        assertTrue(text, text.contains("to 127.0.0.1:\$port"))
    }

    @Test
    fun `the scanner trips on every shape it is meant to stop`() {
        val samples = mapOf(
            "the code in a message" to """AppLogger.i(TAG, "Pairing code submitted: ${'$'}code")""",
            "the code by braces" to """AppLogger.i(TAG, "code=${'$'}{code}")""",
            "the code as an argument" to """UsbDebuggingEvents.record(context, line(code))""",
            "a resolved host" to """AppLogger.i(TAG, "pairing at ${'$'}{info.host}:${'$'}port")""",
            "a host variable" to """AppLogger.i(TAG, "to ${'$'}host:${'$'}port")""",
            "a Wi-Fi name" to """AppLogger.i(TAG, "joined ${'$'}{wifi.ssid}")""",
            "a network name" to """TransportTimeline.event(context, "on ${'$'}networkName")""",
        )
        for ((what, sample) in samples) {
            val found = Scanner.statements(sample).flatMap { Scanner.problems(it) }
            assertTrue("the scanner missed: $what", found.isNotEmpty())
        }
    }

    @Test
    fun `the scanner lets the shapes the service really uses through`() {
        val allowed = listOf(
            """AppLogger.i(TAG, "Pairing code submitted (${'$'}{code.length} chars) to 127.0.0.1:${'$'}port at +${'$'}{sinceCreateMs()}ms")""",
            """AppLogger.i(TAG, "ADB pairing succeeded on port ${'$'}port")""",
            """AppLogger.e(TAG, "startForeground failed", it)""",
        )
        for (sample in allowed) {
            val found = Scanner.statements(sample).flatMap { Scanner.problems(it) }
            assertEquals(sample, emptyList<String>(), found)
        }
    }
}
