/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-D (N2-011, r1 findings 1, 2, 4, 5): the veto INSIDE the lock, run through the real seams [AdbShell.armBehindVeto] and
 * [AdbShell.closeBehindVeto] with a gate that flips after the screen's own look, and a counter standing in for `tcpip:` / `usb:`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineRecordingVetoTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        PendingDisarmStore(app).clear()
    }

    @After fun tearDown() {
        unmockkAll()
        PendingDisarmStore(app).clear()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
    }

    /** A gate that answers null to the screen's look and [later] to every look after it, as a call beginning in between would. */
    private class FlippingGate(private val later: CallBlock?) {
        var looks = 0
        fun ask(): CallBlock? = (looks++).let { if (it == 0) null else later }
    }

    @Test
    fun `a call that begins after the screen look refuses the arm and tcpip never goes out`() {
        val gate = FlippingGate(CallBlock.CALL_UP)
        assertNull("the screen's own look sees nothing", gate.ask())
        var tcpip = 0
        val result = AdbShell.armBehindVeto(app, { gate.ask() }) { tcpip++; LoopbackArm.ARMED }
        assertEquals(LoopbackArm.BUSY_CALL, result)
        assertEquals("no adbd restart", 0, tcpip)
    }

    @Test
    fun `a live recording refuses the arm with the recording words`() {
        var tcpip = 0
        val result = AdbShell.armBehindVeto(app, { CallBlock.RECORDING_LIVE }) { tcpip++; LoopbackArm.ARMED }
        assertEquals(LoopbackArm.BUSY_RECORDING, result)
        assertEquals(0, tcpip)
    }

    @Test
    fun `a veto that throws is an unreadable state, so the arm is refused`() {
        var tcpip = 0
        val result = AdbShell.armBehindVeto(app, { throw IllegalStateException("x") }) { tcpip++; LoopbackArm.ARMED }
        assertEquals(LoopbackArm.BUSY_CALL, result)
        assertEquals(0, tcpip)
    }

    @Test
    fun `with nothing up the arm runs exactly once and its answer is returned`() {
        var tcpip = 0
        val result = AdbShell.armBehindVeto(app, { null }) { tcpip++; LoopbackArm.PORT_DID_NOT_COME_UP }
        assertEquals(LoopbackArm.PORT_DID_NOT_COME_UP, result)
        assertEquals(1, tcpip)
    }

    @Test
    fun `a call that begins after the screen look refuses the close and usb never goes out`() {
        val gate = FlippingGate(CallBlock.CALL_UP)
        gate.ask()
        var usb = 0
        val closed = AdbShell.closeBehindVeto(app, { gate.ask() }) { usb++; true }
        assertFalse(closed)
        assertEquals("no adbd restart", 0, usb)
    }

    @Test
    fun `a veto that throws refuses the close, and nothing up lets it run once`() {
        var usb = 0
        assertFalse(AdbShell.closeBehindVeto(app, { error("x") }) { usb++; true })
        assertEquals(0, usb)
        assertTrue(AdbShell.closeBehindVeto(app, { null }) { usb++; true })
        assertEquals(1, usb)
    }

    @Test
    fun `a refusal inside the lock on the close becomes the pending close while our listener is open`() {
        assertTrue(OfflineRecording.leftOpenAfterDisable(mayDisarm = true, listenerOpen = false, vetoedInLock = true) { true })
        assertFalse("a listener that is not open needs no pending close", OfflineRecording.leftOpenAfterDisable(true, false, true) { false })
        assertFalse("no refusal and the screen allowed it: nothing left open", OfflineRecording.leftOpenAfterDisable(true, false, false) { true })
        assertTrue("the screen's own skip with an open listener", OfflineRecording.leftOpenAfterDisable(false, true, false) { false })
    }

    @Test
    fun `a request from an older generation is refused inside the lock as MODE_CHANGED and usb never goes out`() {
        val store = PendingDisarmStore(app).also { it.set() }
        assertNull("same generation, built-in mode: nothing blocks", OfflineRecording.modeBlock(app, store))
        TransportGenerationStore(app).bump()
        assertEquals(CallBlock.MODE_CHANGED, OfflineRecording.modeBlock(app, store))
        var usb = 0
        assertFalse(AdbShell.closeBehindVeto(app, { OfflineRecording.modeBlock(app, store) }) { usb++; true })
        assertEquals(0, usb)
    }

    @Test
    fun `Shizuku mode is refused inside the lock as MODE_CHANGED and usb never goes out`() {
        val store = PendingDisarmStore(app).also { it.set() }
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        assertEquals(CallBlock.MODE_CHANGED, OfflineRecording.modeBlock(app, store))
        var usb = 0
        assertFalse(AdbShell.closeBehindVeto(app, { OfflineRecording.modeBlock(app, store) }) { usb++; true })
        assertEquals(0, usb)
    }

    @Test
    fun `the in-lock look never asks the recorder host over a binder call`() {
        mockkObject(RecorderConnection)
        every { RecorderConnection.service } throws AssertionError("a binder call under the ADB lock")
        // Unreadable reads are fine here (the gate may throw in Robolectric); what matters is that the host was never asked.
        CallBlockReason.nowInLock(app)
        verify(exactly = 0) { RecorderConnection.service }
    }
}
