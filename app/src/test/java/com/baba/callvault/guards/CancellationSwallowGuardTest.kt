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
        private val builders = Regex("launch|async|withContext|coroutineScope|supervisorScope|withTimeout\\w*")
        private val swallow = Regex("""\brunCatching\s*\{|\bcatch\s*\(\s*\w+\s*:\s*(?:java\.lang\.|kotlin\.)?(?:Exception|Throwable)\s*\)""")
        private val cancellationCatch = Regex("""\bcatch\s*\(\s*\w+\s*:\s*(?:[\w.]*\.)?CancellationException\s*\)""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val regions = GuardKit.functions(cl).filter { it.isSuspend }.map { it.bodyStart..it.bodyEnd } +
                GuardKit.lambdaBlocksAfter(cl.masked, builders)
            return swallow.findAll(cl.masked)
                .filter { m ->
                    val at = m.range.first
                    val enclosing = regions.filter { at in it }
                    enclosing.isNotEmpty() && enclosing.none { cancellationCatch.containsMatchIn(cl.masked.substring(it.first, at)) }
                }
                .map { cl.hit(it.range.first) }
                .toList()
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
        """.trimIndent()
        assertEquals(4, Scanner.scan(src).size)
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
}
