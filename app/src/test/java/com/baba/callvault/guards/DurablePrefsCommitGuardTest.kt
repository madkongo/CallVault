package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-9 (BabApps #402c, fixer-checklist item 5): preferences that must survive a process kill are written with commit(),
 * off the main thread. A class marked @DurablePrefs may not call apply() or edit {} without commit = true, and each
 * commit needs withContext(Dispatchers.IO) in the same function or an offMain = "<caller>" on the annotation.
 * No baseline: the marked set is small and starts clean.
 */
class DurablePrefsCommitGuardTest {

    object Scanner {
        private val marker = Regex("""@DurablePrefs\b""")
        private val offMainNamed = Regex("""@DurablePrefs\s*\(\s*offMain\s*=\s*"[^"]*\S[^"]*"""")
        private val async = Regex("""\.apply\(\)|\bedit\s*\{""")
        private val commit = Regex("""\.commit\(\)|\bcommit\s*=\s*true""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            if (!marker.containsMatchIn(cl.code)) return emptyList()
            val hits = async.findAll(cl.masked).map { cl.hit(it.range.first) }.toMutableList()
            if (!offMainNamed.containsMatchIn(cl.code)) {
                val fns = GuardKit.functions(cl)
                commit.findAll(cl.masked).forEach { m ->
                    val fn = fns.filter { m.range.first in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart }
                    val body = fn?.let { cl.masked.substring(it.bodyStart, it.bodyEnd + 1) }.orEmpty()
                    if (!body.contains("withContext") && !body.contains("Dispatchers.IO")) hits += cl.hit(m.range.first)
                }
            }
            return hits.distinctBy { it.line }
        }
    }

    @Test
    fun durablePrefsAreCommittedOffTheMainThread() {
        val found = GuardKit.mainSources().mapNotNull { (p, s) -> Scanner.scan(s).takeIf { it.isNotEmpty() }?.let { p to it } }
        val message = found.joinToString("\n") { (p, h) -> "$p\n" + h.joinToString("\n") { "  line ${it.line}: ${it.text}" } }
        assertTrue("@DurablePrefs classes must commit(), off the main thread (checklist 5):\n$message", found.isEmpty())
    }

    @Test
    fun theMarkedSetIsNotEmpty() {
        val marked = GuardKit.mainSources().filter { it.second.contains("@DurablePrefs") }.map { it.first }
        assertTrue("PendingDisarm and TranscriptionDeferrals are marked: $marked", marked.size >= 2)
    }

    @Test
    fun flagsApplyAndUnnamedCommitsOnly() {
        val apply = "@DurablePrefs(offMain = \"w\") class A { fun f(p: P) { p.edit().putInt(\"k\", 1).apply() } }"
        val commitMain = "@DurablePrefs class B { fun f(p: P) { p.edit().putInt(\"k\", 1).commit() } }"
        val commitIo = "@DurablePrefs class C { suspend fun f(p: P) = withContext(Dispatchers.IO) { p.edit().putInt(\"k\", 1).commit() } }"
        val commitNamed = "@DurablePrefs(offMain = \"TranscriptionWorker.doWork\") class D { fun f(p: P) { p.edit().putInt(\"k\", 1).commit() } }"
        val ktxCommit = "@DurablePrefs(offMain = \"w\") class F { fun f(p: P) { p.edit(commit = true) { putInt(\"k\", 1) } } }"
        val ktxApply = "@DurablePrefs(offMain = \"w\") class G { fun f(p: P) { p.edit { putInt(\"k\", 1) } } }"
        val unmarked = "class E { fun f(p: P) { p.edit().putInt(\"k\", 1).apply() } }"
        assertEquals(1, Scanner.scan(apply).size)
        assertEquals(1, Scanner.scan(commitMain).size)
        assertEquals(0, Scanner.scan(commitIo).size)
        assertEquals(0, Scanner.scan(commitNamed).size)
        assertEquals(0, Scanner.scan(unmarked).size)
        assertEquals(0, Scanner.scan(ktxCommit).size)
        assertEquals(1, Scanner.scan(ktxApply).size)
    }
}
