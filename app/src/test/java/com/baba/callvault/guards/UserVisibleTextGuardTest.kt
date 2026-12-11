package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-11 (BabApps #402; N2-097 and N2-143): text a person reads must come from a string resource in their language, never
 * from a literal or an exception message. Fails on a Toast whose text is a literal, a template or `.reason` / `.message`,
 * on a NotificationChannel or NotificationChannelGroup with a literal name, and on setContentTitle / setContentText
 * with a literal. There is no baseline: the target is 0. A literal with no letters in it ("$percent%") is not text.
 */
class UserVisibleTextGuardTest {

    object Scanner {
        private val call = Regex("""\b(Toast\.makeText|NotificationChannelGroup|NotificationChannel|setContentTitle|setContentText)\s*\(""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val hits = mutableListOf<Hit>()
            for (m in call.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val args = splitTopLevel(cl.masked.substring(open + 1, close), cl.code.substring(open + 1, close))
                val textArg = when (m.groupValues[1]) {
                    "Toast.makeText" -> args.getOrNull(1)
                    "NotificationChannel", "NotificationChannelGroup" -> args.getOrNull(1)
                    else -> args.getOrNull(0)
                } ?: continue
                if (isLiteralText(textArg.trim()) || Regex("""\.(?:reason|message|localizedMessage)\s*$""").containsMatchIn(textArg.trim())) {
                    hits += cl.hit(open)
                }
            }
            return hits
        }

        private fun isLiteralText(arg: String): Boolean {
            if (!arg.startsWith("\"")) return false
            val letters = arg.replace(Regex("""\$\{[^}]*\}|\$\w+"""), "")
            return Regex("""\p{L}""").containsMatchIn(letters)
        }

        /** The code text of each top-level argument; [masked] decides where the commas are. */
        private fun splitTopLevel(masked: String, code: String): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var from = 0
            for (i in masked.indices) {
                when (masked[i]) {
                    '(', '{', '[' -> depth++
                    ')', '}', ']' -> depth--
                    ',' -> if (depth == 0) { parts += code.substring(from, i); from = i + 1 }
                }
            }
            parts += code.substring(from)
            return parts
        }
    }

    @Test
    fun noUserVisibleTextThatIsNotAStringResource() {
        val found = GuardKit.mainSources().mapNotNull { (p, s) -> Scanner.scan(s).takeIf { it.isNotEmpty() }?.let { p to it } }
        val message = found.joinToString("\n") { (p, hits) -> "$p\n" + hits.joinToString("\n") { "  line ${it.line}: ${it.text}" } }
        assertTrue("User-visible text must be a string resource (localized), never a literal or an exception message:\n$message", found.isEmpty())
    }

    @Test
    fun flagsLiteralsAndMessagesAndAcceptsResources() {
        assertEquals(1, Scanner.scan("""Toast.makeText(ctx, "Saved", LENGTH_LONG)""").size)
        assertEquals(1, Scanner.scan("""Toast.makeText(ctx, "Failed: ${'$'}x", LENGTH_LONG)""").size)
        assertEquals(1, Scanner.scan("""Toast.makeText(ctx, outcome.reason, LENGTH_LONG)""").size)
        assertEquals(1, Scanner.scan("""Toast.makeText(ctx, e.message, LENGTH_LONG)""").size)
        assertEquals(1, Scanner.scan("""NotificationChannelGroup(id, "Recording")""").size)
        assertEquals(1, Scanner.scan("""NotificationChannel(ID, "Errors", IMPORTANCE_HIGH)""").size)
        assertEquals(1, Scanner.scan("""b.setContentTitle("Hello")""").size)
        assertEquals(0, Scanner.scan("""Toast.makeText(ctx, ctx.getString(R.string.x), LENGTH_LONG)""").size)
        assertEquals(0, Scanner.scan("""NotificationChannel(ID, ctx.getString(R.string.y), IMPORTANCE_LOW)""").size)
        assertEquals(0, Scanner.scan("""b.setContentText("${'$'}percent%")""").size)
    }
}
