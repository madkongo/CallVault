package com.baba.callvault.integrations.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #419: the observer's off verdicts, as the lines it writes (the observer calls these and AdbShell.decision, nothing else). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdOffVerdictLinesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `every off verdict has its own key and names itself and its inputs`() {
        val lines = WirelessDebuggingOffCause.values().map { WdOffVerdictLines.offVerdict(it, 1200L, true, WifiState.CONNECTED, false, WdEvidence.ABSENT) }
        assertEquals(lines.size, lines.map { it.key }.toSet().size)
        lines.forEachIndexed { i, l ->
            val v = WirelessDebuggingOffCause.values()[i]
            assertEquals(WdOffVerdictLines.SITE_VERDICT, l.site)
            val text = l.text.render()
            assertTrue(text, text.contains("verdict=$v") && text.contains("wifi=CONNECTED") && text.contains("ms since last on=1200"))
        }
    }

    @Test
    fun `the key ignores the numbers so a repeated verdict is thinned`() {
        val a = WdOffVerdictLines.offVerdict(WirelessDebuggingOffCause.USER, 10L, false, WifiState.CONNECTED, false, WdEvidence.ABSENT)
        val b = WdOffVerdictLines.offVerdict(WirelessDebuggingOffCause.USER, 99999L, false, WifiState.CONNECTED, false, WdEvidence.ABSENT)
        assertEquals(a.key, b.key)
    }

    @Test
    fun `settled user line says what CallVault will do, and the key follows the override setting`() {
        val off = WdOffVerdictLines.settledUser(false, 1000L)
        val on = WdOffVerdictLines.settledUser(true, 1000L)
        assertTrue(off.text.render().contains("will leave it off"))
        assertTrue(on.text.render().contains("may switch it back on"))
        assertNotEquals(off.key, on.key)
        assertEquals(WdOffVerdictLines.SITE_SETTLED, off.site)
    }

    @Test
    fun `settled Android lines carry the verdict and the link change, none when absent`() {
        for (v in WirelessDebuggingSettledVerdict.values().filter { it != WirelessDebuggingSettledVerdict.USER && it != WirelessDebuggingSettledVerdict.ANDROID_SHUTDOWN }) {
            val l = WdOffVerdictLines.settledAndroid(v, null)
            assertEquals(v.name, l.key)
            assertTrue(l.text.render(), l.text.render().contains("($v; link change: none)"))
        }
        assertTrue(WdOffVerdictLines.settledAndroid(WirelessDebuggingSettledVerdict.ANDROID_LINK_CHANGED, LinkChangeEvidence("onLost", 300L)).text.render().contains("link change: onLost 300ms before the switch-off"))
        // A shutdown says what happened; it has no Wi-Fi change to report (BabApps #434, N2-033).
        val shutdown = WdOffVerdictLines.settledAndroid(WirelessDebuggingSettledVerdict.ANDROID_SHUTDOWN, null)
        assertEquals("ANDROID_SHUTDOWN", shutdown.key)
        assertTrue(shutdown.text.render(), shutdown.text.render().contains("shutting down") && !shutdown.text.render().contains("link change"))
    }

    @Test
    fun `through the observer's call a verdict reaches the timeline once per change`() {
        AdbShell.forgetDecisionLogForTest()
        context.filesDir.listFiles()?.filter { it.name.startsWith("usb_debugging_events") }?.forEach { it.delete() }
        fun say(l: WdDecisionLine) = AdbShell.decision(context, l.site, l.key, l.text)
        say(WdOffVerdictLines.offVerdict(WirelessDebuggingOffCause.USER, 5L, false, WifiState.CONNECTED, false, WdEvidence.ABSENT))
        say(WdOffVerdictLines.offVerdict(WirelessDebuggingOffCause.USER, 6L, false, WifiState.CONNECTED, false, WdEvidence.ABSENT))
        say(WdOffVerdictLines.settledUser(false, 1000L))
        val t = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertEquals(t, 1, t.lines().count { it.contains("verdict=USER") })
        assertTrue(t, t.contains("switched off by hand"))
        assertFalse(t, t.contains("verdict=OURS"))
    }

    @Test
    fun `a verdict line reaches the setup journal as well as the timeline`() {
        com.baba.callvault.utils.SetupJournal.forgetForTest()
        com.baba.callvault.utils.SetupJournal.init(context)
        AdbShell.forgetDecisionLogForTest()
        val l = WdOffVerdictLines.offVerdict(WirelessDebuggingOffCause.USER, 5L, false, WifiState.CONNECTED, false, WdEvidence.ABSENT)
        AdbShell.decision(context, l.site, l.key, l.text)
        val journal = com.baba.callvault.utils.SetupJournal.readForReport().orEmpty()
        assertTrue(journal, journal.contains("verdict=USER"))
    }
}
