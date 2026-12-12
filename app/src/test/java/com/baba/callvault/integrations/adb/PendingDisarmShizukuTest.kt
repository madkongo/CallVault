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
import io.mockk.every
import io.mockk.mockkConstructor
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
 * W3-G05 §6 (G05-B, N2-015): a pending close of the off-Wi-Fi listener restarts adbd (`usb:`), which stops a non-root Shizuku and our
 * recorder with it. In Shizuku mode (or an unreadable mode) the close is HELD: no ADB I/O at all, the mark kept, one always-on line per
 * process. Built-in mode keeps today's rules. Through the real [OfflineRecording.runPendingDisarmIfDue] and the async path's body.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingDisarmShizukuTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val store get() = PendingDisarmStore(app)
    private val held = "pending close of the off-Wi-Fi listener held: Shizuku mode (closing restarts adbd, which stops Shizuku)"

    @Before
    fun setUp() {
        OfflineRecording.resetForTest()
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
        store.clear()
        app.getSharedPreferences("cv_pending_disarm", 0).edit().clear().commit()
        mockkObject(AdbShell)
        every { AdbShell.isOwnLoopbackListenerOpen(any()) } returns false
        every { AdbShell.disarmLoopback(any(), any()) } returns true
        every { AdbShell.ownLoopbackListenerOpenOrUnknown(any()) } returns true
        AppPreferences(app).setOfflineRecordingEnabled(false)
    }

    @After
    fun tearDown() {
        unmockkAll()
        OfflineRecording.resetForTest()
        app.getSharedPreferences("cv_pending_disarm", 0).edit().clear().commit()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    private fun timeline() = UsbDebuggingEvents.readForReport(app).orEmpty()
    private fun count(s: String, part: String) = s.windowed(part.length).count { it == part }

    @Test
    fun `Shizuku mode holds the close, touches nothing and keeps the mark`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        store.set()

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("test tick"))

        assertTrue("the mark is kept, not dropped", store.isPending)
        assertNull("no call-end stamp written in Shizuku mode", store.callEndedAtWallMs)
        verify(exactly = 0) { AdbShell.isOwnLoopbackListenerOpen(any()) }
        verify(exactly = 0) { AdbShell.disarmLoopback(any(), any()) }
        verify(exactly = 0) { AdbShell.asAdbUser(any(), any(), any<() -> Any?>()) }
        assertTrue(timeline(), timeline().contains(held))
    }

    @Test
    fun `the held line is written once per process`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        store.set()

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("tick 1"))
        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("tick 2"))
        OfflineRecording.runPendingDisarmNow(app, DisarmTrigger.of("call end"), callJustEnded = true)

        assertEquals(1, count(timeline(), held))
    }

    @Test
    fun `the call-end path in Shizuku mode writes no stamp and closes nothing`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        store.set()

        OfflineRecording.runPendingDisarmNow(app, DisarmTrigger.of("call end"), callJustEnded = true)

        assertTrue(store.isPending)
        assertNull(store.callEndedAtWallMs)
        verify(exactly = 0) { AdbShell.disarmLoopback(any(), any()) }
    }

    @Test
    fun `an unreadable mode counts as Shizuku`() {
        store.set()
        mockkConstructor(AppPreferences::class)
        every { anyConstructed<AppPreferences>().getPrivilegedMode() } throws IllegalStateException("unreadable")

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("test tick"))

        assertTrue(store.isPending)
        verify(exactly = 0) { AdbShell.isOwnLoopbackListenerOpen(any()) }
        verify(exactly = 0) { AdbShell.disarmLoopback(any(), any()) }
        assertTrue(timeline(), timeline().contains("pending close of the off-Wi-Fi listener held: the mode is unreadable, treated as Shizuku"))
    }

    @Test
    fun `built-in mode keeps today's rules (a closed listener drops the mark)`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        store.set()

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("test tick"))

        verify { AdbShell.isOwnLoopbackListenerOpen(any()) }
        assertFalse("DROP: the listener is already closed", store.isPending)
        assertFalse(timeline().contains(held))
    }

    // ---- round 2 (rv-g05b-r1 general L2, L3) ----

    @Test
    fun `in Shizuku mode a listener positively read as closed (after a reboot) drops the mark, said once`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        store.set()
        every { AdbShell.ownLoopbackListenerOpenOrUnknown(any()) } returns false

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("test tick"))

        assertFalse("DROP: the listener is already closed", store.isPending)
        verify(exactly = 0) { AdbShell.disarmLoopback(any(), any()) }
        assertTrue(timeline(), timeline().contains("pending close of the off-Wi-Fi listener dropped: the listener is already closed (Shizuku mode)"))
        assertFalse(timeline().contains(held))
    }

    @Test
    fun `in Shizuku mode an unreadable listener keeps the mark held`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        store.set()
        every { AdbShell.ownLoopbackListenerOpenOrUnknown(any()) } returns null

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("test tick"))

        assertTrue(store.isPending)
        assertTrue(timeline(), timeline().contains(held))
    }

    @Test
    fun `a call-end time from before Shizuku mode is forgotten, so built-in mode waits its full quiet period again`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        store.set()
        store.recordCallEnded(1_000L)

        OfflineRecording.runPendingDisarmIfDue(app, DisarmTrigger.of("test tick"))

        assertTrue(store.isPending)
        assertNull("unknown again: the next built-in look records now and waits the quiet period", store.callEndedAtWallMs)
    }
}
