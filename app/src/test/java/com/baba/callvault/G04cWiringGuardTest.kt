package com.baba.callvault

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G04-C wiring: the pieces that need a service or a view-model harness to run are held by what the source says,
 * in order. These read src/main like the other guards; each assertion names the line it protects.
 */
class G04cWiringGuardTest {
    private val base: File = listOf("src/main", "app/src/main").map { File(it, "java/com/baba/callvault") }.first { it.isDirectory }

    private fun text(path: String): String = File(base, path).readText()

    private fun body(src: String, header: String): String {
        val start = src.indexOf(header)
        assertTrue("$header not found", start >= 0)
        val next = src.indexOf("\n    fun ", start + header.length).let { if (it < 0) src.length else it }
        return src.substring(start, next)
    }

    @Test fun `N2-114 a successful approval ends in the ordinary release`() {
        val b = body(text("integrations/adb/AdbShell.kt"), "fun approveCurrentNetworkIfWanted")
        val ok = b.indexOf("approveNetworkViaRecorder")
        val ours = b.indexOf("recordOurEnable")
        val release = b.indexOf("releaseWirelessDebugging(context, \"network approved\")")
        assertTrue("release call missing", release >= 0)
        assertTrue("release must come after the approval and after our write is recorded", ok in 0 until ours && ours < release)
        assertTrue("release must be reached only on the success path, before the return true", b.indexOf("return true", release) > release)
        assertTrue("a failed approval returns before the release", b.indexOf("return false", ok) in ok until release)
    }

    @Test fun `N2-102 Home passes the live recorder state into the PAIRING_LOST rule`() {
        // The rule itself is run by HomePairingLossRuleTest; this only pins that the real site feeds it the live binder state.
        val src = text("ui/viewmodels/HomeViewModel.kt")
        val at = src.indexOf("return withPairingLoss(")
        assertTrue("call site missing", at >= 0)
        assertTrue("recorderConnected must be RecorderConnection.isConnected", src.substring(at, src.indexOf("\n        )", at)).contains("recorderConnected = RecorderConnection.isConnected"))
    }

    @Test fun `N2-070 every outcome has its own notice with Try again`() {
        val src = text("integrations/adb/AdbPairingService.kt")
        val outcomes = Regex("enum class PairingOutcome[^{]*\\{([^;]*);", RegexOption.DOT_MATCHES_ALL)
        val enumSrc = listOf("integrations/adb/AdbPairingService.kt", "integrations/adb/PairingProof.kt", "integrations/adb/PairingRun.kt")
            .map { File(base, it) }.filter { it.isFile }.joinToString("\n") { it.readText() }
        val names = outcomes.find(enumSrc)!!.groupValues[1].split(",").map { it.trim().substringBefore("(") }.filter { it.matches(Regex("[A-Z_]+")) }
        assertTrue("outcomes not found", names.size >= 5)
        val whenBlock = src.substring(src.indexOf("private fun outcomeNotification"))
        names.forEach { assertTrue("no notice for $it", whenBlock.contains("PairingOutcome.$it ->")) }
        assertTrue("Try again action missing", whenBlock.contains("REQ_TRY_AGAIN"))
    }

    @Test fun `N2-070 Pair again on Home and in Settings checks Wi-Fi first`() {
        listOf("ui/screens/HomeScreen.kt", "ui/screens/SettingsReliabilityRows.kt").forEach {
            val src = text(it)
            assertTrue("$it must start pairing through PairAgain", src.contains("PairAgain.begin(context)"))
            assertTrue("$it must not start the service directly", !src.contains("AdbPairingService.start(context)"))
        }
    }
}
