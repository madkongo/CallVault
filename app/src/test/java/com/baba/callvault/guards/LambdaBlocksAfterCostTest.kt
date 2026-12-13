package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #601: [GuardKit.lambdaBlocksAfter] backtracked cubically over a long whitespace run after a name with no `{`
 * (an `import ...withContext` line before a file KDoc, which [GuardKit.clean] blanks to spaces). Two guards spent minutes
 * per suite run in it. These tests pin the cost and the blocks it still finds.
 */
class LambdaBlocksAfterCostTest {

    private val names = Regex("launch|withContext|withTimeout\\w*|async|flow")

    @Test(timeout = 5_000) // milliseconds; the linear form takes a few
    fun aNameBeforeALongBlankedCommentIsCheap() {
        // 3,000 blanked chars: milliseconds when linear; billions of steps when cubic (measured 2026-12-13: 1,000 chars 1.3 s,
        // 2,000 chars 11 s under load; the cubic form needs well over the bound at 3,000).
        val src = "import kotlinx.coroutines.withContext\n\n" + "/** " + "x".repeat(BLANK_RUN) + " */\nclass A\n"
        val masked = GuardKit.clean(src).masked
        assertEquals(emptyList<IntRange>(), GuardKit.lambdaBlocksAfter(masked, names))
    }

    @Test
    fun theSameBlocksAreStillFound() {
        val src = """
            fun a(s: CoroutineScope) {
                s.launch { one() }
                withContext(Dispatchers.IO)   { two() }
                withTimeout(5_000)
                {
                    three()
                }
                val d = s.async<Int> { 4 }
                val f = flow (a) (b) { emit(5) }
                withContext(x) // comment
                    { six() }
                return@withContext false
            }
        """.trimIndent()
        val cl = GuardKit.clean(src)
        val blocks = GuardKit.lambdaBlocksAfter(cl.masked, names)
        assertEquals(listOf(2, 3, 5, 8, 9, 11), blocks.map { cl.lineOf(it.first) })
        assertEquals(listOf(2, 3, 7, 8, 9, 11), blocks.map { cl.lineOf(it.last) })
    }

    private companion object {
        const val BLANK_RUN = 3_000
    }
}
