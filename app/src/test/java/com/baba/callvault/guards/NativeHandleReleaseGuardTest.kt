package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G-10 (BabApps #402): a codec, extractor, muxer, recorder or file descriptor that is not released on every path leaks a
 * native handle (a leaked descriptor can be closed twice or by the garbage collector under another owner). The creating
 * function must release it in `.use {}` or in a `finally` block. Ratchet per file; a function that hands the object to
 * another owner goes in guards/NativeHandleRelease.txt with the name of what releases it.
 */
class NativeHandleReleaseGuardTest {

    object Scanner {
        private val create = Regex(
            """\bMediaCodec\.create\w+\(|\bMediaExtractor\(\)|\bMediaMuxer\(|\bAudioRecord\(|\bParcelFileDescriptor\.(?:open|createPipe|dup|adoptFd|fromFd)\("""
        )
        private val use = Regex("""\.use\s*\{""")
        private val releaseCall = Regex("""\.(?:release|close)\(\)""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            return create.findAll(cl.masked).mapNotNull { m ->
                val at = m.range.first
                val fn = fns.filter { at in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart }
                    ?: return@mapNotNull cl.hit(at)
                val body = cl.masked.substring(fn.bodyStart, fn.bodyEnd + 1)
                val released = use.containsMatchIn(body) || finallyBlocks(body).any { releaseCall.containsMatchIn(it) }
                if (released) null else cl.hit(at)
            }.toList()
        }

        private fun finallyBlocks(body: String): List<String> = Regex("""\bfinally\s*\{""").findAll(body).mapNotNull { f ->
            val open = f.range.last
            val close = GuardKit.matching(body, open)
            if (close > open) body.substring(open, close) else null
        }.toList()
    }

    @Test
    fun noNewUnreleasedNativeHandles() {
        GuardKit.ratchet(
            "NativeHandleRelease",
            "G-10: a native handle created in a function that neither uses .use {} nor releases it in a finally block.",
            GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
            "Fix: create the object inside the try that releases it, or use .use {}.",
        )
    }

    @Test
    fun acceptsUseAndFinallyAndFlagsTheRest() {
        val ok = """
            fun a(f: File) { ParcelFileDescriptor.open(f, M).use { it.fd } }
            fun b() { val c = MediaCodec.createDecoderByType("x"); try { c.start() } finally { c.release() } }
        """.trimIndent()
        val bad = """fun c() { val e = MediaExtractor(); e.setDataSource(x); e.readSampleData() }"""
        assertEquals(0, Scanner.scan(ok).size)
        assertEquals(1, Scanner.scan(bad).size)
    }
}
