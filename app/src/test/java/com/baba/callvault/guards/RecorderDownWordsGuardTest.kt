/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G07-B (CH10, design W3-G07 §0): one diagnosis, every surface. Every surface that says why recording is down takes its cause
 * from `ReadinessNoticeText.current` and its words from `ReadinessNoticeText.downTextNow` / `textNow`; no surface picks its own
 * sentence by mode. Scanned on code with comments and strings blanked ([GuardKit.clean]).
 */
class RecorderDownWordsGuardTest {

    private val sources = GuardKit.mainSources().associate { (p, s) -> p.replace('\\', '/') to GuardKit.clean(s).masked }

    private fun src(path: String) = sources[path] ?: error("missing $path")

    object Scanner {
        /** The off-Wi-Fi promise (N2-072) and the mode-picked boot warning are gone from code. */
        val retired = Regex("""\bnotif_health_recorder_text\b(?!_shizuku)|\bnotif_health_recorder_title\b|\bwarnRecorderUnavailable\b""")

        /** A mode read inside the body of the recorder-down cause: the sentence picked by mode. */
        fun picksByMode(body: String) = Regex("""needsShizuku|getPrivilegedMode""").containsMatchIn(body)

        /** The body of the `describeCause = { ... }` lambda in the keep-alive. */
        fun describeCauseBody(src: String): String {
            val start = src.indexOf("describeCause = {")
            require(start >= 0) { "describeCause not found" }
            var depth = 0
            for (i in src.indexOf('{', start) until src.length) {
                when (src[i]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) return src.substring(start, i + 1)
                }
            }
            error("unbalanced")
        }
    }

    @Test
    fun noSurfaceUsesTheRetiredModePickedWords() {
        val hits = sources.filter { (_, s) -> Scanner.retired.containsMatchIn(s) }.keys
        assertTrue("retired recorder-down words or function still used in: $hits", hits.isEmpty())
    }

    @Test
    fun theDownAlertCauseComesFromTheOneDiagnosisNotTheMode() {
        val body = Scanner.describeCauseBody(src("services/recording/DaemonKeepAliveService.kt"))
        assertTrue(body, body.contains("ReadinessNoticeText.current("))
        assertTrue(body, body.contains("ReadinessNoticeText.downTextNow("))
        assertFalse("describeCause must not pick its sentence by mode: $body", Scanner.picksByMode(body.substringBefore("RecorderDownAlertRunner.Cause(")))
    }

    @Test
    fun everyBootAndShizukuSurfacePostsThroughTheOneFunctionWithItsSource() {
        val expected = mapOf(
            "services/boot/AdbConnectionService.kt" to "DownSource.BOOT",
            // BabApps #538: the held-back boot alert is the start-up window's end, judged by StartupNotices (the keep-alive tick only asks it to).
            "services/boot/StartupNotices.kt" to "DownSource.STARTUP_END",
            "server/ShizukuLifecycleWatcher.kt" to "DownSource.SHIZUKU_DIED",
        )
        expected.forEach { (path, source) ->
            val s = src(path)
            assertTrue("$path must call warnRecorderDownNow with $source", Regex("""warnRecorderDownNow\([^)]*$source""").containsMatchIn(s))
        }
        assertTrue(Regex("""warnRecorderDownNow\([^)]*DownSource\.SHIZUKU_NO_BIND""").containsMatchIn(src("server/ShizukuLifecycleWatcher.kt")))
    }

    @Test
    fun theNotifierTakesItsWordsFromTheDiagnosis() {
        val s = src("system/health/SilentFailureNotifier.kt")
        val body = s.substring(s.indexOf("fun warnRecorderDownNow("))
            .let { it.substring(0, it.indexOf("\n    fun ").takeIf { i -> i > 0 } ?: it.length) }
        assertTrue(body, body.contains("ReadinessNoticeText.current("))
        assertTrue(body, body.contains("ReadinessNoticeText.downTextNow("))
        assertFalse(body, Scanner.picksByMode(body))
    }

    @Test
    fun theRetiredPatternTrips() {
        assertTrue(Scanner.retired.containsMatchIn("R.string.notif_health_recorder_text)"))
        assertTrue(Scanner.retired.containsMatchIn("SilentFailureNotifier.warnRecorderUnavailable(c)"))
        assertFalse(Scanner.retired.containsMatchIn("R.string.notif_health_recorder_text_shizuku"))
        assertEquals(true, Scanner.picksByMode("if (prefs.getPrivilegedMode().needsShizuku) a else b"))
    }
}
