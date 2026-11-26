package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G-1 (BabApps #402): a plain `runCatching {}` or `catch (e: Exception|Throwable)` inside a suspend function or a
 * coroutine builder also catches the CancellationException that is meant to stop the coroutine, so the work goes on
 * after it was cancelled. Ratchet per file. Pass by using `runCatchingSuspend {}` (utils/CancellationSafe.kt), or by
 * putting `catch (e: CancellationException) { throw e }` first.
 */
class CancellationSwallowGuardTest {

    object Scanner {
        /**
         * Lambdas that run as a coroutine body. `launchIn(scope)` takes no lambda of its own: the lambda that runs under it is the
         * `onEach { }` before it, so `onEach` stands for it here.
         */
        private val builders = Regex(
            "launch|async|withContext|coroutineScope|supervisorScope|withTimeout\\w*|flow|callbackFlow|channelFlow|produce|runBlocking|" +
                "suspendCancellableCoroutine|suspendCoroutine|onEach|collect|collectLatest|launchIn"
        )
        private val runCatchingStart = Regex("""\brunCatching\s*\{""")
        private val catchAll = Regex("""\bcatch\s*\(\s*\w+\s*:\s*((?:java\.lang\.|kotlin\.)?(?:Exception|Throwable))\s*\)\s*\{""")
        private val catchClause = Regex("""\bcatch\s*\(\s*\w+\s*:\s*([\w.]+)\s*\)\s*\{""")
        private val cancellation = Regex("""\bCancellationException\b""")
        private val rethrowHelpers = Regex("""\b(?:rethrowCancellation|throwIfCancellation|throwIfCancelled|rethrowIfCancelled|ensureNotCancelled)\b""")

        private class Clause(val start: Int, val type: String, val bodyStart: Int, val bodyEnd: Int)

        /** Each `catch` clause's start offset -> every catch clause of the same try, in order. */
        private fun clausesByStart(m: String): Map<Int, List<Clause>> {
            val out = mutableMapOf<Int, List<Clause>>()
            for (t in Regex("""\btry\s*\{""").findAll(m)) {
                var at = GuardKit.matching(m, t.range.last)
                if (at < 0) continue
                val clauses = mutableListOf<Clause>()
                while (true) {
                    var k = at + 1
                    while (k < m.length && m[k].isWhitespace()) k++
                    val c = catchClause.matchAt(m, k) ?: break
                    val open = c.range.last
                    val close = GuardKit.matching(m, open).takeIf { it >= 0 } ?: break
                    clauses += Clause(k, c.groupValues[1], open, close)
                    at = close
                }
                clauses.forEach { out[it.start] = clauses }
            }
            return out
        }

        /** True when the `runCatching { }` block closing at [close] is followed by a rethrow of cancellation, or by getOrThrow(). */
        private fun rethrowsAfter(m: String, close: Int): Boolean {
            var k = close + 1
            while (k < m.length && m[k].isWhitespace()) k++
            val rest = m.substring(k, minOf(m.length, k + 400))
            if (rest.startsWith(".getOrThrow()")) return true
            if (rethrowHelpers.find(rest.take(60)) != null && rest.startsWith(".")) return true
            if (!rest.startsWith(".onFailure")) return false
            val open = rest.indexOf('{').takeIf { it >= 0 } ?: return false
            val end = GuardKit.matching(rest, open).takeIf { it >= 0 } ?: return false
            val body = rest.substring(open, end)
            return cancellation.containsMatchIn(body) || rethrowHelpers.containsMatchIn(body)
        }

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val m = cl.masked
            val regions = GuardKit.functions(cl).filter { it.isSuspend }.map { it.bodyStart..it.bodyEnd } +
                GuardKit.lambdaBlocksAfter(m, builders)
            val clauses = clausesByStart(m)
            val hits = mutableListOf<Int>()
            for (r in runCatchingStart.findAll(m)) {
                val at = r.range.first
                if (regions.none { at in it }) continue
                val close = GuardKit.matching(m, r.range.last)
                if (close >= 0 && rethrowsAfter(m, close)) continue
                hits += at
            }
            for (c in catchAll.findAll(m)) {
                val at = c.range.first
                if (regions.none { at in it }) continue
                val siblings = clauses[at].orEmpty()
                val mine = siblings.firstOrNull { it.start == at }
                val earlierCancellation = siblings.takeWhile { it.start != at }.any { cancellation.containsMatchIn(it.type) }
                val body = mine?.let { m.substring(it.bodyStart, it.bodyEnd) }.orEmpty()
                val rethrowsInBody = cancellation.containsMatchIn(body) || rethrowHelpers.containsMatchIn(body)
                if (earlierCancellation || rethrowsInBody) continue
                hits += at
            }
            return hits.sorted().map { cl.hit(it) }
        }
    }

    @Test
    fun noNewCancellationSwallowing() {
        val found = GuardKit.mainSources().associate { (path, src) -> path to Scanner.scan(src) }
        GuardKit.ratchet(
            "CancellationSwallow",
            "G-1: runCatching / catch (Exception|Throwable) in a suspend body or coroutine builder without a CancellationException rethrow.",
            found,
            "Fix: use runCatchingSuspend {} from utils/CancellationSafe.kt, or add catch (e: CancellationException) { throw e } first.",
        )
    }

    @Test
    fun flagsTheSwallowingShapes() {
        val src = """
            suspend fun a() { runCatching { work() } }
            suspend fun b() { try { work() } catch (e: Exception) { log(e) } }
            fun c(scope: CoroutineScope) { scope.launch { try { x() } catch (t: Throwable) { } } }
            suspend fun d() = withContext(IO) { runCatching { x() }.getOrNull() }
            fun e() = flow { emit(runCatching { x() }.getOrNull()) }
            fun f() = callbackFlow<Int> { runCatching { x() } }
            fun g() = runBlocking { runCatching { x() } }
            fun h() = produce<Int> { runCatching { x() } }
            fun i(c: Cont) = suspendCancellableCoroutine<Int> { cont -> runCatching { x() } }
            fun j(f: Flow<Int>, s: CoroutineScope) = f.onEach { runCatching { x() } }.launchIn(s)
        """.trimIndent()
        assertEquals(10, Scanner.scan(src).size)
    }

    @Test
    fun ignoresSafeAndNonSuspendShapes() {
        val src = """
            suspend fun a() { try { work() } catch (e: CancellationException) { throw e } catch (e: Exception) { log(e) } }
            suspend fun b() { runCatchingSuspend { work() } }
            fun c() { runCatching { work() } }
            fun d() { try { x() } catch (e: Exception) { } }
            // suspend fun e() { runCatching { x() } }
            val s = "suspend fun f() { runCatching { x() } }"
        """.trimIndent()
        assertEquals(emptyList<Hit>(), Scanner.scan(src))
    }

    @Test
    fun acceptsTheRethrowFormsTheCodeUses() {
        val src = """
            suspend fun a() { runCatching { work() }.onFailure { if (it is CancellationException) throw it } }
            suspend fun b() { runCatching { work() }.onFailure { it.rethrowCancellation() }.getOrNull() }
            suspend fun c() { runCatching { work() }.rethrowCancellation() }
            suspend fun d() { runCatching { work() }.getOrThrow() }
            suspend fun e() { try { work() } catch (t: Throwable) { if (t is CancellationException) throw t; log(t) } }
            suspend fun f() { try { work() } catch (t: Throwable) { t.rethrowCancellation() } }
        """.trimIndent()
        assertEquals(emptyList<Hit>(), Scanner.scan(src))
    }

    @Test
    fun aCancellationCatchProtectsOnlyItsOwnTry() {
        val src = """
            suspend fun a() {
                try { one() } catch (e: CancellationException) { throw e } catch (e: Exception) { log(e) }
                try { two() } catch (e: Exception) { log(e) }
                runCatching { three() }
            }
        """.trimIndent()
        assertEquals(listOf(3, 4), Scanner.scan(src).map { it.line })
    }

    @Test
    fun anExpressionBodyContinuesAfterALineEndingInAnOperator() {
        val src = """
            suspend fun a(x: Int?): Int = x ?:
                runCatching { work() }.getOrDefault(0) +
                1
            fun b() = 1
        """.trimIndent()
        assertEquals(listOf(2), Scanner.scan(src).map { it.line })
    }
}
