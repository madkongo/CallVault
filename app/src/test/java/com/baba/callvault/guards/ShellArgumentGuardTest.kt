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
        private val entry = Regex("""\b(?:shellOnce|shell|runShell|exec\w*|execute|newProcess|ProcessBuilder|AdbShell\.(?:open(?:Shell|Exec)|shell\w*|run\w*|exec\w*))\s*\(""")
        private val interpolation = Regex("""\$\{([^}]*)\}|\$([A-Za-z_]\w*)""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val hits = mutableListOf<Hit>()
            val fns = GuardKit.functions(cl)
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
                // A command built in a local val and passed by name: its template is what the shell parses (same function only).
                for ((declAt, template) in GuardKit.localTemplates(cl, fns, open, cl.masked.substring(open, close))) {
                    for (i in interpolation.findAll(template)) {
                        if (i.groupValues[1].trim().startsWith("ShellArg.quote(")) continue
                        hits += cl.hit(declAt + i.range.first)
                    }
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
        // Only AdbShell calls that run a command: a label or a socket name is not parsed by a shell.
        assertEquals(0, Scanner.scan("""AdbShell.reviveAdbdIfStopped(ctx, "early check ${'$'}label")""").size)
        assertEquals(0, Scanner.scan("""AdbShell.openLocalAbstract(ctx, "${'$'}prefix${'$'}scid")""").size)
        assertEquals(1, Scanner.scan("""AdbShell.openShell(ctx, "pkill -f ${'$'}needle")""").size)
    }

    @Test
    fun followsALocalValPassedToTheShell() {
        val bad = "fun f(key: String) {\n    val cmd = \"cmd notification get ${'$'}key\"\n    shell(cmd)\n}"
        val good = "fun f(key: String) {\n    val cmd = \"cmd notification get ${'$'}{ShellArg.quote(key)}\"\n    shell(cmd)\n}"
        val unrelated = "fun f(key: String) {\n    val label = \"key ${'$'}key\"\n    shell(\"id\")\n    log(label)\n}"
        assertEquals(listOf(2), Scanner.scan(bad).map { it.line })
        assertEquals(0, Scanner.scan(good).size)
        assertEquals(0, Scanner.scan(unrelated).size)
    }
}
