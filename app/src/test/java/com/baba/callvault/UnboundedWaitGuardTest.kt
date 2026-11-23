package com.baba.callvault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ratchet for docs/dev-notes/unbounded-waits-policy.md (BabApps #402, fixer-checklist item 3). A wait with no deadline
 * hangs its thread for good when the other side never answers (a cloud call, a binder, WorkManager, a dead worker).
 * This guard counts, per file, four shapes of such wait and fails when a file exceeds its baseline; a file missing from
 * the baseline may have none. A justified exception goes in [baseline] with its reason
 * in the policy doc; removing one means lowering the number (the stale check enforces it).
 *
 * Rules (see [UnboundedWaits.scan]):
 *  1. FUTURE_GET     `.get()` with no arguments on a Future-like receiver.
 *  2. THREAD_JOIN    `.join()` with no arguments on a Thread.
 *  3. LATCH_AWAIT    `.await()` with no arguments on a CountDownLatch.
 *  4. COMMON_POOL    `supplyAsync` / `runAsync` without an executor argument.
 * Coroutine `Deferred.await()` / `Job.join()` are not matched (cancellable; bound them with withTimeout*).
 */
class UnboundedWaitGuardTest {

    data class Hit(val line: Int, val rule: String, val text: String)

    object UnboundedWaits {
        private const val FUTURE_GET = "FUTURE_GET"
        private const val THREAD_JOIN = "THREAD_JOIN"
        private const val LATCH_AWAIT = "LATCH_AWAIT"
        private const val COMMON_POOL = "COMMON_POOL"

        // One level of nested parentheses in a call's arguments: getWorkInfosForUniqueWork(X.NAME(1)).
        private const val ARGS = """\((?:[^()]|\([^()]*\))*\)"""

        private val futureProducerGet = Regex(
            """\b(?:getWorkInfos\w*|enqueue\w*|submit|supplyAsync|runAsync|\w*Futures?\w*)(?:$ARGS)?\s*\??\.get\(\s*\)"""
        )
        private val futureDecl = Regex(
            """\b(?:val|var)\s+(\w+)\s*(?::\s*[\w.]*Future\b|=\s*[\w.]*(?:CompletableFuture|Futures?)\b|=[^\n]*?\b(?:getWorkInfos\w*|enqueue\w*|submit|supplyAsync|runAsync)\b)"""
        )
        private val threadDecl = Regex(
            """\b(?:val|var)\s+(\w+)\s*(?::\s*(?:java\.lang\.)?Thread\b|=\s*(?:java\.lang\.)?(?:Thread\s*[({]|thread\s*[({]))"""
        )
        private val threadDirectJoin = Regex("""(?:\bThread\s*(?:$ARGS)?\s*(?:\{[^{}]*\})?|\bthread\s*$ARGS\s*(?:\{[^{}]*\})?|\w*Thread\w*)\s*\??\.join\(\s*\)""")
        private val latchDecl = Regex("""\b(?:val|var)\s+(\w+)\s*(?::\s*[\w.]*CountDownLatch\b|=\s*[\w.]*CountDownLatch\s*\()""")
        private val latchDirectAwait = Regex("""(?:CountDownLatch\s*$ARGS|\b\w*[Ll]atch\w*)\s*\??\.await\(\s*\)""")
        private val asyncStart = Regex("""\b(supplyAsync|runAsync)\b\s*([({])""")

        /** Replaces comments with spaces (keeping line numbers) so a doc comment can mention `.get()`. */
        fun stripComments(src: String): String {
            val out = StringBuilder(src.length)
            var i = 0
            while (i < src.length) {
                val c = src[i]
                val next = if (i + 1 < src.length) src[i + 1] else ' '
                when {
                    c == '/' && next == '/' -> while (i < src.length && src[i] != '\n') { out.append(' '); i++ }
                    c == '/' && next == '*' -> {
                        while (i < src.length && !(src[i] == '*' && i + 1 < src.length && src[i + 1] == '/')) {
                            out.append(if (src[i] == '\n') '\n' else ' '); i++
                        }
                        if (i < src.length) { out.append("  "); i += 2 }
                    }
                    else -> { out.append(c); i++ }
                }
            }
            return out.toString()
        }

        private fun lineOf(text: String, offset: Int) = text.take(offset).count { it == '\n' } + 1

        /** True when the call whose "(" is at [open] has a top-level comma, i.e. a second (executor) argument. */
        private fun hasSecondArgument(text: String, open: Int): Boolean {
            var depth = 0
            var i = open
            while (i < text.length) {
                when (text[i]) {
                    '(', '{', '[' -> depth++
                    ')', '}', ']' -> { depth--; if (depth == 0) return false }
                    ',' -> if (depth == 1) return true
                }
                i++
            }
            return false
        }

        fun scan(source: String): List<Hit> {
            val text = stripComments(source)
            val lines = text.lines()
            val hits = mutableListOf<Hit>()
            fun add(offset: Int, rule: String) {
                val n = lineOf(text, offset)
                hits += Hit(n, rule, lines[n - 1].trim())
            }
            futureProducerGet.findAll(text).forEach { add(it.range.first, FUTURE_GET) }
            futureDecl.findAll(text).map { it.groupValues[1] }.distinct().forEach { name ->
                Regex("""\b${Regex.escape(name)}\s*\??\.get\(\s*\)""").findAll(text).forEach { add(it.range.first, FUTURE_GET) }
            }
            threadDirectJoin.findAll(text).forEach { add(it.range.first, THREAD_JOIN) }
            threadDecl.findAll(text).map { it.groupValues[1] }.distinct().forEach { name ->
                Regex("""\b${Regex.escape(name)}\s*\??\.join\(\s*\)""").findAll(text).forEach { add(it.range.first, THREAD_JOIN) }
            }
            latchDirectAwait.findAll(text).forEach { add(it.range.first, LATCH_AWAIT) }
            latchDecl.findAll(text).map { it.groupValues[1] }.distinct().forEach { name ->
                Regex("""\b${Regex.escape(name)}\s*\??\.await\(\s*\)""").findAll(text).forEach { add(it.range.first, LATCH_AWAIT) }
            }
            asyncStart.findAll(text).forEach { m ->
                val opener = m.groupValues[2]
                if (opener == "{" || !hasSecondArgument(text, m.range.last)) add(m.range.first, COMMON_POOL)
            }
            return hits.distinctBy { it.line to it.rule }.sortedBy { it.line }
        }

        fun advice(rule: String): String = when (rule) {
            FUTURE_GET -> "use get(timeout, unit) and cancel(true) the future on timeout (a timed-out get does not stop the work)"
            THREAD_JOIN -> "use join(millis), then interrupt the thread or close what it blocks on if it is still alive"
            LATCH_AWAIT -> "use await(timeout, unit) and handle the false result (release or cancel the work)"
            else -> "pass a dedicated, named executor as the second argument (never the common pool for binder/shell calls) and cancel on timeout"
        }
    }

    /**
     * file (relative to the callvault package) -> allowed count, as of 2026-11-23. Add an entry only with a one-line
     * reason in docs/dev-notes/unbounded-waits-policy.md.
     */
    private val baseline: Map<String, Int> = mapOf(
        "server/SingleFlight.kt" to 1 // joinTimeoutMs == null waits for the run; no caller passes a deadline yet (C133)
    )

    private val root: File = listOf(File("src/main/java/com/baba/callvault"), File("app/src/main/java/com/baba/callvault"))
        .first { it.isDirectory }

    private fun scanAll(): Map<String, List<Hit>> = root.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".kt") }
        .associate { it.relativeTo(root).path to UnboundedWaits.scan(it.readText()) }
        .filterValues { it.isNotEmpty() }

    @Test
    fun noNewUnboundedWaits() {
        val over = scanAll().filter { (file, hits) -> hits.size > (baseline[file] ?: 0) }
        val message = over.entries.joinToString("\n") { (file, hits) ->
            "$file: ${hits.size} found, ${baseline[file] ?: 0} allowed\n" + hits.joinToString("\n") {
                "  line ${it.line} [${it.rule}] ${it.text}\n    -> fix: ${UnboundedWaits.advice(it.rule)}"
            }
        }
        assertTrue(
            "Wait with no deadline (see docs/dev-notes/unbounded-waits-policy.md). Add a timeout plus cancel/close, or a " +
                "dedicated executor; do not raise the baseline unless the policy doc names the reason:\n$message",
            over.isEmpty()
        )
    }

    @Test
    fun baselineIsNotStale() {
        val found = scanAll()
        val stale = baseline.filter { (file, n) -> n > (found[file]?.size ?: 0) }
            .map { (file, n) -> "$file: baseline $n, found ${found[file]?.size ?: 0}" }
        assertTrue("Lower these baselines to the real count:\n" + stale.joinToString("\n"), stale.isEmpty())
    }

    // ---- the matcher itself, on synthetic fixtures ----

    private fun rules(src: String) = UnboundedWaits.scan(src).map { it.rule }

    @Test
    fun matcherFlagsEveryUnboundedShape() {
        assertEquals(listOf("FUTURE_GET"), rules("val r = WorkManager.getInstance(c).getWorkInfosForUniqueWork(N).get()"))
        assertEquals(listOf("FUTURE_GET"), rules("val f = pool.submit { 1 }\nval v = f.get()"))
        assertEquals(listOf("FUTURE_GET"), rules("val infos = wm.getWorkInfosByTag(T)\n    .get()"))
        assertEquals(listOf("THREAD_JOIN"), rules("val t = Thread { work() }\nt.start()\nt.join()"))
        assertEquals(listOf("THREAD_JOIN"), rules("readerThread?.join()"))
        assertEquals(listOf("LATCH_AWAIT"), rules("val done = CountDownLatch(1)\ndone.await()"))
        assertEquals(listOf("COMMON_POOL"), rules("CompletableFuture.supplyAsync { shell() }"))
        assertEquals(listOf("COMMON_POOL"), rules("CompletableFuture.runAsync(Runnable { x(1, 2) })"))
    }

    @Test
    fun matcherIgnoresBoundedAndUnrelatedCalls() {
        val ok = """
            // f.get() in a comment, and t.join()
            /* done.await() */
            val a = AtomicBoolean(false); if (a.get()) {}
            val m = mapOf(1 to 2); m.get(1); prefs.get()
            val x = fut.get(5, TimeUnit.SECONDS)
            val t = Thread { }; t.join(500L)
            val l = CountDownLatch(1); l.await(2, TimeUnit.SECONDS)
            CompletableFuture.supplyAsync({ shell(1, 2) }, executor)
            CompletableFuture.runAsync(Runnable { x() }, executor)
            val job = scope.launch { }; job.join()
            val d = scope.async { 1 }; d.await()
            val name = settings.get()
        """.trimIndent()
        assertEquals(emptyList<Hit>(), UnboundedWaits.scan(ok))
    }

    @Test
    fun hitCarriesLineNumberAndAdvice() {
        val hits = UnboundedWaits.scan("a()\nb()\nval t = Thread { }\nt.join()")
        assertEquals(1, hits.size)
        assertEquals(4, hits[0].line)
        assertTrue(UnboundedWaits.advice(hits[0].rule).contains("join(millis)"))
    }
}
