package com.baba.callvault.system.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.SetupJournal
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G-4 (BabApps #402): the behaviour half of the always-on privacy guard. One line that holds every private value goes
 * through the four always-on sinks, the stored text is read back, and none of the values may survive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlwaysOnLogPrivacyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val phone = "+972541234567"
    private val lanIp = "192.168.1.23"
    private val contact = "Dana Levi"
    private val fileName = "20261126_101234.123+0200_out_Dana Levi.m4a"
    private val uriFolder = "primary%3ACallVault%2FDana%20Levi"
    private val line = "saved $fileName from $phone via $lanIp:5555 at content://com.android.externalstorage.documents/tree/$uriFolder"

    private fun assertClean(sink: String, stored: String?) {
        val text = stored.orEmpty()
        assertTrue("$sink stored nothing", text.isNotBlank())
        listOf(phone, "541234567", lanIp, contact, "Dana", "Levi", uriFolder).forEach {
            assertFalse("$sink kept '$it': $text", text.contains(it))
        }
    }

    @Test
    fun theRedactorRemovesEveryPrivateValue() {
        val cleaned = AlwaysOnRedactor.clean(line)
        listOf(phone, lanIp, contact, uriFolder).forEach { assertFalse("kept '$it': $cleaned", cleaned.contains(it)) }
    }

    @Test
    fun usbDebuggingEventsKeepsNoPrivateValue() {
        UsbDebuggingEvents.record(context, line)
        assertClean("UsbDebuggingEvents", UsbDebuggingEvents.readForReport(context))
    }

    @Test
    fun transportTimelineKeepsNoPrivateValue() {
        File(context.filesDir, "usb_debugging_events.txt").delete()
        TransportTimeline.event(context, line)
        assertClean("TransportTimeline", UsbDebuggingEvents.readForReport(context))
    }

    @Test
    fun callEndLogKeepsNoPrivateValue() {
        File(context.filesDir, "usb_debugging_events.txt").delete()
        CallEndLog.record(context, line)
        assertClean("CallEndLog", UsbDebuggingEvents.readForReport(context))
    }

    @Test
    fun setupJournalKeepsNoPrivateValue() {
        File(context.filesDir, "setup-journal.log").delete()
        SetupJournal.init(context)
        SetupJournal.clear()
        SetupJournal.record("CV:SetupReport", "2026-11-26 10:12:34.123 [I] CV:SetupReport: $line")
        assertClean("SetupJournal", SetupJournal.readForReport())
    }
}
