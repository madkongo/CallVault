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

    @Test fun `N2-114 the approval site hands its release to the settle rule`() {
        // The order (record, then release, only on success) is run by ApprovalAndRefusalSitesTest; this pins the real site's wiring.
        val b = body(text("integrations/adb/AdbShell.kt"), "fun approveCurrentNetworkIfWanted")
        assertTrue("site must call settleNetworkApproval", b.contains("settleNetworkApproval("))
        assertTrue("the release must be the ordinary one", b.contains("releaseWirelessDebugging(context, \"network approved\")"))
        assertTrue("our write must be recorded by the recordOurs step", b.indexOf("recordOurs") in 0 until b.indexOf("recordOurEnable"))
    }

    @Test fun `N2-102 the connect site feeds the live recorder state into the refusal rule`() {
        val src = text("integrations/adb/AdbShell.kt")
        val at = src.indexOf("settleConnectRefusal(context, pairingRequired")
        assertTrue("call site missing", at >= 0)
        assertTrue("recorderConnected must be RecorderConnection.isConnected", src.substring(at, src.indexOf("\n", at)).contains("recorderConnected = RecorderConnection.isConnected"))
    }

    @Test fun `N2-102 Home passes the live recorder state into the PAIRING_LOST rule`() {
        // The rule itself is run by HomePairingLossRuleTest; this only pins that the real site feeds it the live binder state.
        val src = text("ui/viewmodels/HomeViewModel.kt")
        val at = src.indexOf("return withPairingLoss(")
        assertTrue("call site missing", at >= 0)
        assertTrue("recorderConnected must be RecorderConnection.isConnected", src.substring(at, src.indexOf("\n        )", at)).contains("recorderConnected = RecorderConnection.isConnected"))
    }

    @Test fun `N2-123 the switch observer resets the port search only through the change rule`() {
        // The rule is run by ConnectPortFinderGateTest; the observer is a keep-alive service handler with no harness. Device step:
        // change Wireless debugging on, then see the same value reported twice: only the first may reset the port search.
        val src = text("services/recording/WdChangeHandler.kt")
        assertTrue("observer must gate the reset on resetsPortSearch", src.contains("if (resetsPortSearch(previouslySeenOn, nowOn)) com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()"))
    }

    @Test fun `N2-070 the service takes every notice text from the mapped rule and offers Try again`() {
        // The mapping is run by PairingNoticesTest; this pins that the service uses it and keeps the action.
        val src = text("integrations/adb/AdbPairingService.kt")
        val whenBlock = src.substring(src.indexOf("private fun outcomeNotification"))
        assertTrue("service must use PairingNotices.failTextRes", whenBlock.contains("PairingNotices.failTextRes(outcome)"))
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
