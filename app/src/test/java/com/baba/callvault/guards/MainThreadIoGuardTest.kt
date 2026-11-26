package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-3 (BabApps #402): disk and database work on the main thread freezes the screen (C74, C85, C108, C132).
 * (a) `allowMainThreadQueries` is banned outright. (b) In a @Composable body, outside LaunchedEffect / produceState /
 * withContext / launch, a ratchet on file, content-resolver and Dao access. Pass by moving the call into the ViewModel,
 * or into produceState(..) { withContext(IO) { } }.
 */
class MainThreadIoGuardTest {

    object Scanner {
        private val exempt = Regex("LaunchedEffect|produceState|withContext|launch|DisposableEffect")
        private val io = Regex(
            """\bcontentResolver\b|\bopenInputStream\b|\bDocumentFile\.|\.listFiles\(|\.readText\(|\.readBytes\(|\b\w*Dao\(\)|\.commit\(\)"""
        )

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val skip = GuardKit.lambdaBlocksAfter(cl.masked, exempt)
            return GuardKit.functions(cl).filter { it.isComposable }.flatMap { fn ->
                io.findAll(cl.masked.substring(fn.bodyStart, fn.bodyEnd + 1))
                    .map { fn.bodyStart + it.range.first }
                    .filter { at -> skip.none { at in it } }
                    .map { cl.hit(it) }
            }.distinctBy { it.line }
        }
    }

    @Test
    fun allowMainThreadQueriesIsNeverUsed() {
        val used = GuardKit.mainSources().filter { (_, src) -> GuardKit.clean(src).masked.contains("allowMainThreadQueries") }.map { it.first }
        assertTrue("allowMainThreadQueries is banned (a Room query on the main thread freezes the screen): $used", used.isEmpty())
    }

    @Test
    fun noNewMainThreadIoInComposables() {
        GuardKit.ratchet(
            "MainThreadIoCompose",
            "G-3: file, content-resolver or Dao access directly in a @Composable body.",
            GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
            "Fix: move the call into the ViewModel, or into produceState(..) { withContext(Dispatchers.IO) { } }.",
        )
    }

    @Test
    fun flagsIoInComposableBodyOnly() {
        val src = """
            @Composable
            fun Screen(c: Context) {
                val text = remember { File("x").readText() }
                val a = produceState("") { value = withContext(IO) { File("y").readText() } }
                LaunchedEffect(Unit) { c.contentResolver.openInputStream(u) }
            }
            fun notComposable(c: Context) { c.contentResolver.query() }
        """.trimIndent()
        assertEquals(listOf(3), Scanner.scan(src).map { it.line })
    }
}
