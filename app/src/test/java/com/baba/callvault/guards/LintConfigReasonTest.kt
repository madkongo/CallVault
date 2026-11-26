package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G-13 (BabApps #402/#444): every `<ignore>` in app/lint.xml follows an XML comment that states a Reason and an
 * `Owner group: Gnn`. There is no lint-baseline.xml (lint rewrites it and drops comments), so the reason lives here.
 */
class LintConfigReasonTest {

    fun problems(xml: String): List<String> {
        val out = mutableListOf<String>()
        Regex("""<ignore\b""").findAll(xml).forEach { m ->
            val before = xml.substring(0, m.range.first).trimEnd()
            val line = xml.take(m.range.first).count { it == '\n' } + 1
            if (!before.endsWith("-->")) { out += "line $line: <ignore> is not preceded by a comment"; return@forEach }
            val comment = before.substring(before.lastIndexOf("<!--"))
            if (!Regex("""(?i)reason\s*:""").containsMatchIn(comment)) out += "line $line: comment has no 'Reason:'"
            if (!Regex("""Owner group:\s*G\d{2}""").containsMatchIn(comment)) out += "line $line: comment has no 'Owner group: Gnn'"
        }
        return out
    }

    @Test
    fun everyLintIgnoreHasAReasonAndAnOwnerGroup() {
        val file = File(GuardKit.moduleDir, "lint.xml")
        assertTrue("app/lint.xml must exist", file.isFile)
        val p = problems(file.readText())
        assertTrue("lint.xml:\n" + p.joinToString("\n"), p.isEmpty())
    }

    @Test
    fun theCheckRejectsABareIgnore() {
        assertEquals(1, problems("<lint><issue id=\"X\"><ignore path=\"a\" /></issue></lint>").size)
        assertEquals(2, problems("<lint><!-- some words --><issue id=\"X\"/><issue id=\"Y\"><!-- nothing useful --><ignore path=\"a\" /></issue></lint>").size)
        assertEquals(0, problems("<lint><issue id=\"X\"><!-- Reason: r. Owner group: G02. --><ignore path=\"a\" /></issue></lint>").size)
    }
}
