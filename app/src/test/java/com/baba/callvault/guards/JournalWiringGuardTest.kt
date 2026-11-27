package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G02-E (BabApps #432): the app-side AAC paths hand the sample journal to their writer. Every parameter defaults to
 * JournalSink.None, so dropping one argument still compiles and every test still passes, while the recordings of that path
 * silently lose their journal (their raw then goes to the slower parser repair). This scan pins each hand-off:
 *
 * - the engine puts the handoff journal into HandoffReceiver.Target (`journal = ...`);
 * - HandoffReceiver passes `journal = target.journal` into the HandoffEncoder constructor;
 * - HandoffEncoder gives the journal to MediaEncoderIo as its third argument;
 * - the engine builds ScrcpyAudioMuxer (local-ADB path) with `journal = ...`, never JournalSink.None.
 *
 * Limit: it reads call sites as text (comments and strings blanked). It proves the argument is there, not that the sink is
 * open; device run 4 covers the real path.
 */
class JournalWiringGuardTest {

    object Scanner {
        /** The argument lists (masked text, without the outer parentheses) of every call to [callee] in [src]. */
        fun argLists(src: String, callee: String): List<String> {
            val masked = GuardKit.clean(src).masked
            return Regex("""\b${Regex.escape(callee)}\s*\(""").findAll(masked).mapNotNull { m ->
                val open = m.range.last
                val close = GuardKit.matching(masked, open)
                if (close < 0) null else masked.substring(open + 1, close)
            }.toList()
        }

        /** Top-level arguments of one argument list (commas inside nested brackets do not split). */
        fun topLevelArgs(args: String): List<String> {
            val out = mutableListOf<String>()
            var depth = 0
            var start = 0
            args.forEachIndexed { i, c ->
                when (c) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    ',' -> if (depth == 0) { out += args.substring(start, i).trim(); start = i + 1 }
                }
            }
            args.substring(start).trim().takeIf { it.isNotEmpty() }?.let { out += it }
            return out
        }

        fun passesNamedJournal(args: String, value: Regex = Regex("""\S""")): Boolean =
            topLevelArgs(args).any { a ->
                val m = Regex("""^journal\s*=\s*(.+)$""", RegexOption.DOT_MATCHES_ALL).find(a) ?: return@any false
                val v = m.groupValues[1].trim()
                value.containsMatchIn(v) && !v.endsWith("JournalSink.None")
            }
    }

    private fun source(rel: String): String {
        val f = File(GuardKit.mainRoot, rel)
        assertTrue("$rel not found: the journal wiring moved; update this guard with it", f.isFile)
        return f.readText()
    }

    private val engine = "services/recording/AudioRecordingEngine.kt"
    private val receiver = "services/recording/handoff/HandoffReceiver.kt"
    private val encoder = "services/recording/handoff/HandoffEncoder.kt"

    @Test
    fun theEngineGivesTheHandoffTargetAJournal() {
        val calls = Scanner.argLists(source(engine), "HandoffReceiver.Target")
        assertTrue("$engine builds no HandoffReceiver.Target", calls.isNotEmpty())
        calls.forEach { assertTrue("$engine: HandoffReceiver.Target(...) without journal = <sink>: the handoff path loses its journal", Scanner.passesNamedJournal(it)) }
    }

    @Test
    fun theReceiverPassesTargetJournalIntoTheHandoffEncoder() {
        val calls = Scanner.argLists(source(receiver), "HandoffEncoder")
        assertTrue("$receiver builds no HandoffEncoder", calls.isNotEmpty())
        calls.forEach {
            assertTrue(
                "$receiver: HandoffEncoder(...) without journal = target.journal: the handoff encoder writes no journal",
                Scanner.passesNamedJournal(it, Regex("""^target\.journal$""")),
            )
        }
    }

    @Test
    fun theHandoffEncoderGivesTheJournalToMediaEncoderIo() {
        val calls = Scanner.argLists(source(encoder), "MediaEncoderIo")
        assertTrue("$encoder builds no MediaEncoderIo", calls.isNotEmpty())
        calls.forEach {
            val args = Scanner.topLevelArgs(it)
            assertTrue("$encoder: MediaEncoderIo(${args.joinToString()}) has no journal as its third argument", args.size >= 3 && args[2].endsWith("journal"))
        }
    }

    @Test
    fun theLocalAdbMuxerGetsAJournal() {
        val calls = Scanner.argLists(source(engine), "ScrcpyAudioMuxer")
        assertTrue("$engine builds no ScrcpyAudioMuxer", calls.isNotEmpty())
        calls.forEach { assertTrue("$engine: ScrcpyAudioMuxer(...) without journal = <sink>: the local-ADB path loses its journal", Scanner.passesNamedJournal(it)) }
    }

    @Test
    fun theScannerReadsArgumentsNotCommentsOrDefaults() {
        assertEquals(listOf("a, f(b, c), journal = s"), Scanner.argLists("x = M(a, f(b, c), journal = s)", "M"))
        assertEquals(listOf("a", "f(b, c)", "journal = s"), Scanner.topLevelArgs("a, f(b, c), journal = s"))
        assertTrue(Scanner.passesNamedJournal("a, journal = takeJournalSink(context)"))
        assertTrue(!Scanner.passesNamedJournal("a, journal = JournalSink.None"))
        assertTrue(!Scanner.passesNamedJournal(Scanner.argLists("M(a /* journal = s */)", "M").single()))
        assertTrue(!Scanner.passesNamedJournal("a, journal = other", Regex("""^target\.journal$""")))
    }
}
