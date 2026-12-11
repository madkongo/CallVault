package com.baba.callvault.guards

/**
 * G-2 rules LOOP_NO_DEADLINE and COROUTINE_WAIT_NO_TIMEOUT (BabApps #402), scoped to the directories where a hang costs a
 * call: server/, services/recording/, services/call/ and integrations/adb/.
 */
object UnboundedLoopScanner {
    private val scope = listOf("server/", "services/recording/", "services/call/", "integrations/adb/")

    fun inScope(path: String): Boolean = scope.any { path.replace('\\', '/').startsWith(it) }

    private val whileLoop = Regex("""\bwhile\s*\(\s*(?:true|!?[\w.]+(?:\(\))?)\s*\)\s*\{""")
    private val deadline = Regex(
        """elapsedRealtime|deadline|withTimeout|ensureActive|isActive|isInterrupted|\.tryLock\(\s*(?:[1-9][\d_]*L?|[A-Z][A-Z0-9_]*)\s*,|\.(?:poll|await|join|get)\([^)]*(?:TimeUnit|Ms\b|Millis|timeout)""",
        RegexOption.IGNORE_CASE,
    )

    /** `while (true)` and `while (flag)` loops whose body has no deadline, cancellation check or timed wait. */
    fun loops(src: String): List<Hit> {
        val cl = GuardKit.clean(src)
        return whileLoop.findAll(cl.masked).mapNotNull { m ->
            val open = m.range.last
            val close = GuardKit.matching(cl.masked, open)
            if (close < 0) return@mapNotNull null
            if (deadline.containsMatchIn(cl.masked.substring(m.range.first, close))) null else cl.hit(m.range.first)
        }.toList()
    }

    // .await() / .join() with no argument, and kotlinx awaitAll()/joinAll(); a function that is merely called joinAll(.., budgetMs)
    // or declared "fun joinAll(" is not one.
    private val await = Regex("""\.(?:await|join|awaitAll|joinAll)\(\s*\)|(?<![.\w])(?<!fun )(?:awaitAll|joinAll)\s*\((?!\s*\))""")

    /** Deferred.await() / Job.join() with no enclosing withTimeout*; lines the old FUTURE/THREAD/LATCH rules already count are left to them. */
    fun awaits(src: String, alreadyCountedLines: Set<Int>): List<Hit> {
        val cl = GuardKit.clean(src)
        val timeouts = GuardKit.lambdaBlocksAfter(cl.masked, Regex("withTimeout\\w*"))
        return await.findAll(cl.masked)
            .filter { m -> timeouts.none { m.range.first in it } && cl.lineOf(m.range.first) !in alreadyCountedLines }
            .map { cl.hit(it.range.first) }
            .toList()
    }
}
