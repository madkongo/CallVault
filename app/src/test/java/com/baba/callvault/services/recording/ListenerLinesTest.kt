package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G12-A3 (BabApps #442): the ring-listener and call-listener outcomes in the always-on log, once per change, no message text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ListenerLinesTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences("voip_ring_listener", 0).edit().clear().apply()
        CallListenerLines.forgetForTest()
    }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test
    fun `a ring listener outcome is written once, and again only when it changes`() {
        VoipRingListenerAccess.recordLine(app, VoipRingListenerAccess.RingLine.APPROVED)
        VoipRingListenerAccess.recordLine(app, VoipRingListenerAccess.RingLine.APPROVED)
        VoipRingListenerAccess.recordLine(app, VoipRingListenerAccess.RingLine.REMOVED)
        VoipRingListenerAccess.recordLine(app, VoipRingListenerAccess.RingLine.APPROVED)

        val lines = log().lines().filter { it.contains("ring listener:") }
        assertEquals(log(), 3, lines.size)
        assertTrue(lines[0], lines[0].contains("ring listener: approved"))
        assertTrue(lines[1], lines[1].contains("ring listener: removed"))
    }

    @Test
    fun `a refused ring listener says what the system still reports`() {
        VoipRingListenerAccess.recordLine(app, VoipRingListenerAccess.RingLine.FAILED_STILL_NOT_APPROVED)
        assertTrue(log(), log().contains("ring listener: FAILED (the system still reports not approved)"))
    }

    @Test
    fun `the call listener failure names the class and never the message`() {
        CallListenerLines.failed(app, SecurityException("0544557278 READ_PHONE_STATE"))
        CallListenerLines.failed(app, SecurityException("again"))

        val lines = log().lines().filter { it.contains("call listener:") }
        assertEquals(log(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("call listener: registration FAILED (SecurityException)"))
        assertFalse(log(), log().contains("0544557278"))
    }

    @Test
    fun `the call listener registered line is written`() {
        CallListenerLines.registered(app)
        assertTrue(log(), log().contains("call listener: registered (post-boot window)"))
    }
}
