/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G13 §2.5 (N2-151): [com.baba.callvault.system.net.HttpsOnly] is the only way the app opens an HTTP connection, so every
 * request is checked by a policy (https only, or the user's http OK) and its redirects are followed by hand. Scoped to URL
 * openers (brief correction 2): `.openConnection(`, a no-argument `.openStream()` (java.net.URL's), and an OkHttp or
 * HttpClient builder. The ADB stream API (`openStream("shell:…")`, with an argument) and plain `URL(…)` parsing are not
 * openers. Comments and strings are masked first.
 */
class HttpsOnlyGuardTest {

    object Scanner {
        private val opener = Regex("""\.openConnection\s*\(|\.openStream\s*\(\s*\)|\bOkHttpClient\b|\bHttpClient\.new""")
        private const val ALLOWED = "system/net/HttpsOnly.kt"

        fun scan(path: String, src: String): List<Hit> {
            if (path.replace('\\', '/') == ALLOWED) return emptyList()
            val cl = GuardKit.clean(src)
            return opener.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun `no connection is opened outside HttpsOnly`() {
        val hits = GuardKit.mainSources().flatMap { (p, s) -> Scanner.scan(p, s).map { "$p:${it.line}: ${it.text.trim()}" } }
        assertEquals("Open connections through HttpsOnly.open (W3-G13 §2.5):\n" + hits.joinToString("\n"), emptyList<String>(), hits)
    }

    @Test
    fun `the scanner trips on a real opener and not on ADB streams, parsing or comments`() {
        val trips = """val c = URL(u).openConnection() as HttpURLConnection; val s = URL(u).openStream()"""
        val passes = """
            val shell = AdbConnectionManager.getInstance(context).openStream("shell:${'$'}command")
            val parsed = URL(base, location)
            // URL(u).openConnection() in a comment
            val text = "openConnection()"
        """.trimIndent()

        assertEquals(2, Scanner.scan("integrations/X.kt", trips).size)
        assertTrue(Scanner.scan("integrations/Y.kt", passes).isEmpty())
        assertTrue(Scanner.scan("system/net/HttpsOnly.kt", trips).isEmpty())
    }
}
