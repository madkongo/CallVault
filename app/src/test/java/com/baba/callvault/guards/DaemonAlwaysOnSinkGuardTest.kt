package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Kotlin M3 (BabApps #444): the recorder daemon (app_process as the shell uid, or the Shizuku user service) has no app files
 * directory and no app preferences, so it has no per-install salt and cannot write the always-on files. Everything it has to
 * say travels to the app over the binder (diagnosticDump / captureDiagnostics) and is written there, where the app's salt turns
 * one contact into one token. A file under server/ that calls an always-on sink must therefore be app-side code, and is listed in
 * guards/DaemonAlwaysOnSink.txt with the reason. A new file there means someone wired a sink into code that may run in the daemon.
 *
 * Limit: it sees only DIRECT references to the four sink objects in files under server/. A daemon-side class that reaches a sink
 * through another helper, or from outside server/, is not seen; a helper that wraps a sink belongs in the allow list too.
 */
class DaemonAlwaysOnSinkGuardTest {

    object Scanner {
        private val sink = Regex("""\b(?:CallEndLog|TransportTimeline|UsbDebuggingEvents|SetupJournal)\s*\.""")

        fun scan(path: String, src: String): List<Hit> {
            if (!path.replace('\\', '/').startsWith("server/")) return emptyList()
            val cl = GuardKit.clean(src)
            return sink.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noDaemonCodeCallsAnAlwaysOnSink() = GuardKit.ratchet(
        "DaemonAlwaysOnSink",
        "K-M3: a file under server/ calls CallEndLog / TransportTimeline / UsbDebuggingEvents / SetupJournal.",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(p, s) },
        "The daemon has no app salt and no app files: send the text to the app over the binder and log it there. Only app-side classes are listed.",
    )

    @Test
    fun onlyServerFilesAreScanned() {
        assertEquals(1, Scanner.scan("server/A.kt", "fun f() { TransportTimeline.event(c, \"x\") }").size)
        assertEquals(0, Scanner.scan("ui/A.kt", "fun f() { TransportTimeline.event(c, \"x\") }").size)
        assertEquals(0, Scanner.scan("server/A.kt", "// TransportTimeline.event\\nfun f() {}").size)
    }
}
