package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G12-B2 F0b (BabApps #484, design W3-G12B2 §5.2 rule 3, R3 / coordinator 2): the recorder's `captureDiagnostics()` answer is
 * read at ONE choke point, `RecorderDiagnostics.read(service)` (W adds it), because the answer carries free text that must
 * pass through SafeWire before it is logged. Until W, this guard holds the places that read it directly: app code OUTSIDE
 * `server/` (the recorder's own session classes answer the call; they are a different interface and are exempt), a ratchet
 * of 6 (3 in AudioRecordingEngine, 3 in VoipRecordingCoordinator) in guards/DiagnosticsChoke.txt. W takes it to 0. A new
 * reader fails here.
 */
class DiagnosticsChokeGuardTest {

    object Scanner {
        private val CALL = Regex("""\.\s*captureDiagnostics\s*\(\s*\)""")

        /** The only file allowed to read it, once W creates it. */
        private const val CHOKE_POINT = "server/RecorderDiagnostics.kt"

        fun scan(path: String, src: String): List<Hit> {
            val p = path.replace('\\', '/')
            if (p.startsWith("server/") || p.endsWith("/RecorderDiagnostics.kt") || p == CHOKE_POINT) return emptyList()
            val cl = GuardKit.clean(src)
            return CALL.findAll(cl.masked).map { cl.hit(it.range.first) }.toList()
        }
    }

    @Test
    fun noNewCodeReadsTheRecordersDiagnosticsDirectly() = GuardKit.ratchet(
        "DiagnosticsChoke",
        "G12-B2: app code outside server/ reads the recorder's captureDiagnostics() answer directly.",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(p, s) },
        "Read it through RecorderDiagnostics.read(service) (W adds it), so its free-text fields pass SafeWire. No direct read is left.",
    )

    @Test
    fun theBaselineIsZeroAfterW() {
        // W (BabApps #484) replaced the 6 reads F0b listed (3 AudioRecordingEngine, 3 VoipRecordingCoordinator) with RecorderDiagnostics.read.
        assertEquals(emptyMap<String, Int>(), GuardKit.readBaseline("DiagnosticsChoke").mapValues { it.value.first })
    }

    @Test
    fun theScannerSeesADirectReadAndNothingElse() {
        assertEquals(1, Scanner.scan("services/recording/X.kt", "fun f(s: IRecorderService) { s.captureDiagnostics() }").size)
        assertEquals(1, Scanner.scan("services/recording/X.kt", "val d = runCatching { daemon.captureDiagnostics() }.getOrNull()").size)
        assertEquals(1, Scanner.scan("ui/X.kt", "val d = recorder?.captureDiagnostics()").size)
        assertEquals(0, Scanner.scan("server/RecorderServiceImpl.kt", "val d = l.session.captureDiagnostics()").size)
        assertEquals(0, Scanner.scan("server/RecorderDiagnostics.kt", "val d = service.captureDiagnostics()").size)
        assertEquals(0, Scanner.scan("services/recording/X.kt", "// service.captureDiagnostics()\nfun f() {}").size)
        assertEquals(0, Scanner.scan("services/recording/X.kt", "val s = \"service.captureDiagnostics()\"").size)
        assertEquals(0, Scanner.scan("services/recording/X.kt", "override fun captureDiagnostics(): String = \"\"").size)
    }
}
