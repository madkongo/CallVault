package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G-8 (BabApps #402): a value interpolated into a shell command is parsed by the shell, so a name from another app
 * (a notification key, a package, a path) can end the quote and run something else. Every interpolation in a string
 * passed to a shell entry point must be wrapped in ShellArg.quote(x), or sit in guards/ShellArgument.txt with a reason
 * that names its type (enum constant, package name from PackageManager, ...).
 */
class ShellArgumentGuardTest {

    object Scanner {
        private val entry = Regex("""\b(?:shellOnce|shell|runShell|exec\w*|execute|newProcess|ProcessBuilder|AdbShell\.\w+)\s*\(""")
        private val interpolation = Regex("""\$\{([^}]*)\}|\$([A-Za-z_]\w*)""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val hits = mutableListOf<Hit>()
            for (m in entry.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val args = cl.code.substring(open, close)
                for (i in interpolation.findAll(args)) {
                    val expr = i.groupValues[1]
                    if (expr.trim().startsWith("ShellArg.quote(")) continue
                    hits += cl.hit(open + i.range.first)
                }
            }
            return hits.distinctBy { it.line to it.text }
        }
    }

    @Test
    fun noNewUnquotedShellInterpolation() {
        GuardKit.ratchet(
            "ShellArgument",
            "G-8: an interpolated value in a command string passed to a shell entry point, not wrapped in ShellArg.quote().",
            GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
            "Fix: wrap the value in ShellArg.quote(x) (utils/ShellArg.kt).",
        )
    }

    @Test
    fun flagsUnquotedAndAcceptsQuoted() {
        assertEquals(1, Scanner.scan("""shell("cmd notification snooze ${'$'}key")""").size)
        assertEquals(1, Scanner.scan("""AdbShell.run(ctx, "pm path ${'$'}{pkg}")""").size)
        assertEquals(0, Scanner.scan("""shell("cmd notification snooze ${'$'}{ShellArg.quote(key)}")""").size)
        assertEquals(0, Scanner.scan("""log("pm path ${'$'}pkg")""").size)
    }
}
