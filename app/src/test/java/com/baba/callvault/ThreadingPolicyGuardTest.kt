package com.baba.callvault

import org.junit.Assert.assertTrue
import org.junit.Test
import com.baba.callvault.guards.GuardKit
import java.io.File
import com.baba.callvault.guards.Hit as GuardHit

/**
 * Ratchet for docs/dev-notes/threading-policy.md (F4). Hand-made coroutine scopes, runBlocking and raw threads
 * have no named owner yet (the main-thread defects C74, C85, C108, C132 came from that gap), so the policy does not
 * ban the ones that exist; it stops NEW ones from appearing unnoticed. A file may not use more of each than its
 * baseline (guards/Threading*.txt), and a file missing from the baseline may use none. Counts are lowered by the
 * tightenGuardBaselines task; when a new one is justified, name its owner in the policy and raise the number with a reason. GlobalScope is banned.
 */
class ThreadingPolicyGuardTest {

    private val scopePattern = Regex("""\bCoroutineScope\(""")
    private val blockPattern = Regex("""\brunBlocking\s*[{(]""")
    private val threadPattern = Regex("""(?<![\w.])Thread\s*[({]|\bHandlerThread\(|\bExecutors\.new\w+\(""")
    /** kotlin.concurrent.thread { } / thread(name = ..) { }: a raw thread under another name (BabApps #444). */
    private val kotlinThreadPattern = Regex("""(?<![\w.])thread\s*[({]""")
    private val globalPattern = Regex("""\bGlobalScope\b""")

    private fun hitsOf(pattern: Regex): Map<String, List<GuardHit>> = GuardKit.mainRoot.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".kt") }
        .associate { file ->
            file.relativeTo(GuardKit.mainRoot).path to codeLines(file).flatMapIndexed { n, line ->
                pattern.findAll(line).map { GuardHit(n + 1, line) }.toList()
            }
        }

    /** Like [hitsOf], on the source with comments and string contents blanked: "feeder thread(s)" in a message is not a thread. */
    private fun maskedHitsOf(pattern: Regex): Map<String, List<GuardHit>> = GuardKit.mainSources().associate { (path, src) ->
        val cl = GuardKit.clean(src)
        path to pattern.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
    }

    private fun codeLines(file: File): List<String> = file.readLines()
        .map { it.trim() }
        .map { if (it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") || it.startsWith("import ")) "" else it }

    @Test
    fun noNewHandMadeCoroutineScopes() = GuardKit.ratchet(
        "ThreadingScope", "New CoroutineScope(...) without a named owner (see threading-policy.md).", hitsOf(scopePattern),
        "Give it a named owner in the policy, or use an existing scope.",
    )

    @Test
    fun noNewRunBlocking() = GuardKit.ratchet(
        "ThreadingRunBlocking", "New runBlocking (blocks its thread; see threading-policy.md).", hitsOf(blockPattern),
        "Use a suspend function or a launched coroutine.",
    )

    @Test
    fun noNewRawThreadsOrExecutors() = GuardKit.ratchet(
        "ThreadingRawThread", "New raw Thread/HandlerThread/Executor (see threading-policy.md).", hitsOf(threadPattern),
        "Use a coroutine on a named dispatcher, or name the owner in the policy.",
    )

    @Test
    fun noNewKotlinThreadHelpers() = GuardKit.ratchet(
        "ThreadingKotlinThread", "New kotlin.concurrent.thread { } (a raw thread; see threading-policy.md).", maskedHitsOf(kotlinThreadPattern),
        "Use a coroutine on a named dispatcher, or name the owner in the policy.",
    )

    @Test
    fun kotlinThreadPatternMatchesTheHelperAndNotLookalikes() {
        assertTrue(kotlinThreadPattern.containsMatchIn("val t = thread { work() }"))
        assertTrue(kotlinThreadPattern.containsMatchIn("thread(name = \"x\") { work() }"))
        assertTrue(!kotlinThreadPattern.containsMatchIn("val worker = pool.thread(1)"))
        assertTrue(!kotlinThreadPattern.containsMatchIn("readerThread { }"))
        // In a message, not code: left to the masked scan.
        val cl = GuardKit.clean("fun f() { reportFault(\"feeder thread(s) still reading\") }")
        assertTrue(!kotlinThreadPattern.containsMatchIn(cl.masked))
    }

    @Test
    fun globalScopeIsNeverUsed() {
        val found = hitsOf(globalPattern).filterValues { it.isNotEmpty() }.keys.toList()
        assertTrue("GlobalScope is banned (no owner, never cancelled): $found", found.isEmpty())
    }
}
