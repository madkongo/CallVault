package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 F0b round 2 (BabApps #484, design W3-G12B2 §6.1 item 5, general review M2): no NEW always-on file writer.
 * The String forms are marked and the SafeLine forms are typed, but `AlwaysOnWriter.Sink` is an open interface and a file can
 * be appended to by any code. A new file that appends to a file under `filesDir` (`appendText(`, `appendBytes(`,
 * `FileWriter(`, `FileOutputStream(.., true)`, `bufferedWriter(`, `printWriter(`, `StandardOpenOption.APPEND`), or that posts a
 * `Sink` to the always-on writer (`AlwaysOnWriter.post/submit/postChore/postState`, a `Sink {` or a class that implements it,
 * `AlwaysOnFile(`), is therefore a way round every typed entry point. Every such file is listed in
 * guards/AlwaysOnWriterSites.txt with the reason it may write, and its count may not rise: a ratchet. A new file fails here
 * until its owner has argued for it.
 */
class AlwaysOnWriterSitesGuardTest {

    object Scanner {
        private val APPEND = Regex(
            """\.\s*appendText\s*\(|\.\s*appendBytes\s*\(|\bFileWriter\s*\(|\.\s*bufferedWriter\s*\(|\.\s*printWriter\s*\(|\bStandardOpenOption\s*\.\s*APPEND\b|\bMODE_APPEND\b|\bappend\s*=\s*true\b""",
        )
        private val FILE_OUTPUT_APPEND = Regex("""\bFileOutputStream\s*\(""")
        private val SINK = Regex(
            """\bAlwaysOnWriter\s*\.\s*(?:post|submit|postChore|postState|repost)\s*[({]|\bAlwaysOnWriter\s*\.\s*Sink\s*[{(]|\bSink\s*[{(]|\bAlwaysOnFile\s*\(""",
        )
        private val IMPLEMENTS_SINK = Regex("""\b(?:class|object)\s+\w+(?:<[^>]*>)?(?:\s*(?:(?:internal|private)\s+)?(?:constructor\s*)?\([^)]*\))?\s*:\s*[^{\n]*\bSink\b""")

        /** Every append-style file write and every post of a sink to the always-on writer in [src], with the line. */
        fun scan(path: String, src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val hits = sortedMapOf<Int, Hit>()
            for (m in APPEND.findAll(cl.masked)) hits[m.range.first] = cl.hit(m.range.first)
            for (m in FILE_OUTPUT_APPEND.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close > 0 && Regex(""",\s*true\s*$""").containsMatchIn(cl.masked.substring(open + 1, close))) hits[m.range.first] = cl.hit(m.range.first)
            }
            val implemented = IMPLEMENTS_SINK.findAll(cl.masked).map { it.range }.toList()
            for (r in implemented) hits[r.first] = cl.hit(r.first)
            for (m in SINK.findAll(cl.masked)) if (implemented.none { m.range.first in it }) hits[m.range.first] = cl.hit(m.range.first)
            return hits.values.toList()
        }
    }

    @Test
    fun noNewAlwaysOnFileWriterOrSinkExists() = GuardKit.ratchet(
        "AlwaysOnWriterSites",
        "G12-B2 F0b: a file that appends to a file or posts a Sink to the always-on writer, outside the reasoned list.",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(p, s) },
        "Write an always-on line through a typed sink (a typed line on CallEndLog, UsbDebuggingEvents, TransportTimeline and the others). " +
            "A real new file writer is a design change: list it with its reason.",
    )

    @Test
    fun theListHoldsOnlyFilesThatHaveASite() {
        val baseline = GuardKit.readBaseline("AlwaysOnWriterSites")
        assertTrue("the list was not found", baseline.isNotEmpty())
        val found = GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(p, s).size }
        val stale = baseline.filter { (file, entry) -> (found[file] ?: 0) == 0 && entry.first > 0 }.keys
        assertEquals("a listed file has no site any more: run the tighten task", emptySet<String>(), stale)
        assertTrue("every reason says what the file writes", baseline.values.none { it.second == GuardKit.SEED_REASON })
    }

    @Test
    fun everyKindOfNewWriterTrips() {
        fun count(src: String, path: String = "x/New.kt") = Scanner.scan(path, src).size
        assertEquals("appendText", 1, count("fun f(c: Context) { File(c.filesDir, \"x.txt\").appendText(\"line\\n\") }"))
        assertEquals("appendBytes", 1, count("fun f(f: File) { f.appendBytes(b) }"))
        assertEquals("FileWriter", 1, count("val w = BufferedWriter(FileWriter(f, true))"))
        assertEquals("FileOutputStream in append mode", 1, count("val o = FileOutputStream(f, true)"))
        assertEquals("FileOutputStream, a path built inside", 1, count("val o = FileOutputStream(File(dir, \"a\"), true)"))
        assertEquals("bufferedWriter", 1, count("f.bufferedWriter().use { it.write(\"x\") }"))
        assertEquals("printWriter", 1, count("f.printWriter().use { it.println(\"x\") }"))
        assertEquals("the APPEND option", 1, count("Files.write(p, b, StandardOpenOption.APPEND)"))
        assertEquals("a post of a sink", 1, count("fun f() { AlwaysOnWriter.post(1L, { at, l -> mine(at, l) }, line) }"))
        assertEquals("a submit of a sink", 1, count("fun f() { AlwaysOnWriter . submit(1L, sink, line) }"))
        assertEquals("a chore", 1, count("fun f() { AlwaysOnWriter.postChore { trim() } }"))
        assertEquals("a Sink made by hand", 1, count("val s = AlwaysOnWriter.Sink { at, l -> mine(at, l) }"))
        assertEquals("a Sink made by its name", 1, count("val s = Sink { at, l -> mine(at, l) }"))
        assertEquals("a class that implements it", 1, count("class MySink : AlwaysOnWriter.Sink {\n    override fun write(atMs: Long, line: String) {}\n}"))
        assertEquals("an object that implements it", 1, count("private object MySink : Sink {\n    override fun write(atMs: Long, line: String) {}\n}"))
        assertEquals("a new always-on file", 1, count("private val file = AlwaysOnFile(\"mine.txt\", 100_000, 50)"))
        assertEquals("two in one file are two", 2, count("fun f() { a.appendText(\"x\"); b.appendText(\"y\") }"))
        // F0c carry (rv-g12b2-f0b-r2): the append modes the first scanner did not know.
        assertEquals("openFileOutput in MODE_APPEND", 1, count("fun f(c: Context) { c.openFileOutput(\"x.txt\", Context.MODE_APPEND).use { it.write(b) } }"))
        assertEquals("MODE_APPEND on its own", 1, count("val mode = MODE_APPEND"))
        assertEquals("an append = true writer", 1, count("val w = openLog(f, append = true)"))
        assertEquals("append = true with other spacing", 1, count("val w = openLog(f,append=true)"))
    }

    @Test
    fun readingAFileAndCommentsAndStringsDoNotTrip() {
        fun count(src: String) = Scanner.scan("x/New.kt", src).size
        assertEquals(0, count("fun f(f: File) = f.readText()"))
        assertEquals(0, count("fun f(f: File) = f.writeText(\"x\")"))
        assertEquals(0, count("val o = FileOutputStream(f)"))
        assertEquals(0, count("// f.appendText(\"x\") is what the writer does\nfun f() {}"))
        assertEquals(0, count("val s = \"AlwaysOnWriter.post(\""))
        assertEquals(0, count("fun f(sink: AlwaysOnWriter.Sink) = sink.write(1L, \"x\")".replace("AlwaysOnWriter.Sink", "Thing")))
        assertEquals(0, count("fun f() { CallEndLog.record(ctx, line) }"))
        assertEquals("append = false is a rewrite", 0, count("val w = openLog(f, append = false)"))
        assertEquals("a builder's append is not a file append", 0, count("fun f(b: StringBuilder) { b.append(true).append(\"x\") }"))
        assertEquals("MODE_PRIVATE", 0, count("c.openFileOutput(\"x.txt\", Context.MODE_PRIVATE)"))
    }
}
