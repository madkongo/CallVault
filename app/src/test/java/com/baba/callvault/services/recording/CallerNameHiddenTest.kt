/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.CallerName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 W (BabApps #484, design W3-G12B2 §7 W, §5.1 `voipCallerName`): the caller's display name is DATA for the file name and
 * the ignore list, never a log value. It holds today, so this pins it: the type prints hidden, no Arg factory takes it
 * (SafeLogWallGuardsTest.noFactoryTakesACallerName and the API inventory), and no log call in the two files that read the
 * name (VoipRecordingCoordinator, VoipStartEffects) names the variable that holds it. Source-text, line by statement.
 */
class CallerNameHiddenTest {

    private val holders = Regex("""\b(lateCaller|callerFor|readCallerName|voipCallerName|callerName|found)\b""")

    /** The log calls (AppLogger.x, CallEndLog.record) whose statement text, to the end of the call's parentheses, names a holder. */
    private fun leaks(src: String): List<String> {
        val out = ArrayList<String>()
        val start = Regex("""(AppLogger\.[a-z]\(|CallEndLog\.record\()""")
        for (m in start.findAll(src)) {
            var depth = 0
            var i = m.range.last + 1
            var end = i
            while (i < src.length) {
                if (src[i] == '(') depth++
                if (src[i] == ')') { if (depth == 0) { end = i; break }; depth-- }
                i++
            }
            val call = src.substring(m.range.first, end + 1)
            // A literal counts only through its interpolations: the words of the fixed message text do not.
            val code = call.replace(Regex(""""((?:[^"\\]|\\.)*)"""")) { lit ->
                Regex("""\$\{[^}]*\}|\$[A-Za-z_]\w*""").findAll(lit.groupValues[1]).joinToString(" ") { it.value }
            }
            if (holders.containsMatchIn(code)) out += call.lines().first()
        }
        return out
    }

    private fun source(path: String): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return File(root, "com/baba/callvault/$path").readText()
    }

    @Test
    fun theTypePrintsHidden() {
        assertEquals("CallerName(<hidden>)", CallerName("Dana Cohen").toString())
        assertFalse("${CallerName("Dana Cohen")}".contains("Dana"))
    }

    @Test
    fun noLogCallInTheReadersNamesTheCallerHolder() {
        assertEquals(emptyList<String>(), leaks(source("services/recording/VoipRecordingCoordinator.kt")))
        assertEquals(emptyList<String>(), leaks(source("services/recording/VoipStartEffects.kt")))
    }

    @Test
    fun theScannerSeesALeakAndNothingElse() {
        assertEquals(1, leaks("""AppLogger.i(TAG, "name ${'$'}lateCaller")""").size)
        assertEquals(1, leaks("CallEndLog.record(context, \"x\" + readCallerName(service, pkg))").size)
        assertTrue(leaks("""AppLogger.i(TAG, "Caller name found ${'$'}{at / 1000} s into the call")""").isEmpty())
    }
}
