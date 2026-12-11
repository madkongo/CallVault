package com.baba.callvault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.guards.UnboundedLoopScanner
import com.baba.callvault.guards.Hit as GuardHit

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

    private fun scanAll(): Map<String, List<GuardHit>> = GuardKit.mainSources()
        .associate { (path, src) -> path to UnboundedWaits.scan(src).map { GuardHit(it.line, it.text) } }

    @Test
    fun noNewUnboundedWaits() = GuardKit.ratchet(
        "UnboundedWait",
        "Wait with no deadline (see docs/dev-notes/unbounded-waits-policy.md).",
        scanAll(),
        "Add a timeout plus cancel/close, or a dedicated executor: get(timeout) and cancel(true); join(millis) then interrupt; await(timeout); an executor argument.",
    )

    @Test
    fun noNewLoopsWithoutADeadline() = GuardKit.ratchet(
        "UnboundedLoop",
        "G-2 LOOP_NO_DEADLINE: while (true) / while (flag) with no deadline, cancellation check or timed wait, in server/, services/recording/, services/call/, integrations/adb/.",
        GuardKit.mainSources().filter { UnboundedLoopScanner.inScope(it.first) }.associate { (p, s) -> p to UnboundedLoopScanner.loops(s) },
        "Fix: a deadline (elapsedRealtime), ensureActive()/isActive, or close/cancel on timeout. An allow line must name what ends the loop (for example: read() returns -1 when stop() closes the pipe).",
    )

    @Test
    fun noNewAwaitWithoutATimeout() = GuardKit.ratchet(
        "UnboundedCoroutineWait",
        "G-2 COROUTINE_WAIT_NO_TIMEOUT: Deferred.await() / Job.join() with no enclosing withTimeout*, in server/, services/recording/, services/call/, integrations/adb/.",
        GuardKit.mainSources().filter { UnboundedLoopScanner.inScope(it.first) }.associate { (p, s) ->
            p to UnboundedLoopScanner.awaits(s, UnboundedWaits.scan(s).map { it.line }.toSet())
        },
        "Fix: wrap it in withTimeout / withTimeoutOrNull and cancel the work on timeout.",
    )

    @Test
    fun loopMatcherFlagsAnUnboundedLoopAndAcceptsBoundedOnes() {
        val bad = "fun a() { while (true) { val n = input.read(b) ; if (n < 0) break } }"
        val flag = "fun a() { while (running) { step() } }"
        val ok1 = "fun a() { val end = SystemClock.elapsedRealtime() + 5; while (true) { if (SystemClock.elapsedRealtime() > end) break } }"
        val ok2 = "suspend fun a() { while (isActive) { step() } }"
        val ok3 = "fun a() { while (true) { val x = q.poll(5, TimeUnit.SECONDS) ?: break } }"
        assertEquals(1, UnboundedLoopScanner.loops(bad).size)
        assertEquals(1, UnboundedLoopScanner.loops(flag).size)
        assertEquals(0, UnboundedLoopScanner.loops(ok1).size)
        assertEquals(0, UnboundedLoopScanner.loops(ok2).size)
        assertEquals(0, UnboundedLoopScanner.loops(ok3).size)
        val ok4 = "fun a() { while (!stop()) { if (lock.tryLock(250, TimeUnit.MILLISECONDS)) return } }"
        val bad2 = "fun a() { while (!stop()) { if (lock.tryLock()) return } }"
        assertEquals("a timed tryLock is a timed wait", 0, UnboundedLoopScanner.loops(ok4).size)
        assertEquals("an untimed tryLock spins", 1, UnboundedLoopScanner.loops(bad2).size)
        val bad3 = "fun a() { while (!stop()) { if (lock.tryLock(0, TimeUnit.MILLISECONDS)) return } }"
        val ok5 = "fun a() { while (!stop()) { if (lock.tryLock(SLICE_MS, TimeUnit.MILLISECONDS)) return } }"
        assertEquals("a zero-timeout tryLock in a loop spins", 1, UnboundedLoopScanner.loops(bad3).size)
        assertEquals("a named slice constant is a timed wait", 0, UnboundedLoopScanner.loops(ok5).size)
    }

    @Test
    fun awaitMatcherAcceptsAnEnclosingTimeout() {
        assertEquals(1, UnboundedLoopScanner.awaits("suspend fun a(d: Deferred<Int>) { d.await() }", emptySet()).size)
        assertEquals(1, UnboundedLoopScanner.awaits("suspend fun a(j: Job) { j.join() }", emptySet()).size)
        assertEquals(0, UnboundedLoopScanner.awaits("suspend fun a(d: Deferred<Int>) { withTimeout(5000) { d.await() } }", emptySet()).size)
        assertEquals(0, UnboundedLoopScanner.awaits("fun joinAll(threads: List<Thread>, budgetMs: Long): Int = 0", emptySet()).size)
        assertEquals(0, UnboundedLoopScanner.awaits("val stuck = FeederJoin.joinAll(feeders, FEEDER_JOIN_MS)", emptySet()).size)
        assertEquals(1, UnboundedLoopScanner.awaits("suspend fun a(ds: List<Deferred<Int>>) { ds.awaitAll() }", emptySet()).size)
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
