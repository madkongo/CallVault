/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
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
import rikka.shizuku.Shizuku

/**
 * W3-G05 §14.1 (the gate table), §15.1 / §16.3 / MED-4 (a delivery is judged at arrival against the mode the transaction ends in) and
 * §16.2 (the lease renewed per phase). The delivery cases run through the real [ShizukuBackend] callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModeSwitchRulesTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val name = ComponentName("com.baba.callvault", "RecorderUserService")
    private var now = 1_000_000L

    @Before
    fun setUp() {
        ModeSwitchRunner.resetForTest()
        ModeSwitchRunner.clock = { now }
        mockkStatic(Shizuku::class)
        every { Shizuku.pingBinder() } returns true
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
        every { Shizuku.unbindUserService(any(), any(), any()) } returns Unit
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        ShizukuBackend.attach(app)
    }

    @After
    fun tearDown() {
        ShizukuBackend.stop(remove = true)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        ModeSwitchRunner.resetForTest()
        unmockkAll()
    }

    // ---- §14.1 gate table ----

    @Test
    fun `gate - the host recording refuses whatever the phone says`() {
        assertEquals(GateResult.REFUSED_CALL, ModeSwitchGate.decide(true, callActive = false, phoneSaysCallUp = false))
    }

    @Test
    fun `gate - an idle host with a call signal refuses`() {
        assertEquals(GateResult.REFUSED_CALL, ModeSwitchGate.decide(false, callActive = true, phoneSaysCallUp = null))
    }

    @Test
    fun `gate - an idle host and no call passes`() {
        assertEquals(GateResult.PASS, ModeSwitchGate.decide(false, callActive = false, phoneSaysCallUp = null))
    }

    @Test
    fun `gate - a hung host on a phone that positively says no call passes`() {
        assertEquals(GateResult.PASS_HOST_SILENT_PHONE_IDLE, ModeSwitchGate.decide(null, callActive = false, phoneSaysCallUp = false))
    }

    @Test
    fun `gate - a hung host with the phone unreadable or a call signal refuses as unknown`() {
        assertEquals(GateResult.REFUSED_UNKNOWN, ModeSwitchGate.decide(null, callActive = false, phoneSaysCallUp = null))
        assertEquals(GateResult.REFUSED_UNKNOWN, ModeSwitchGate.decide(null, callActive = false, phoneSaysCallUp = true))
        assertEquals(GateResult.REFUSED_UNKNOWN, ModeSwitchGate.decide(null, callActive = true, phoneSaysCallUp = false))
    }

    @Test
    fun `gate - a host whose isRecording hangs past the bound reads as unknown, a dead one as idle`() {
        val hung = mockk<IRecorderService>(relaxed = true) {
            every { asBinder() } returns mockk(relaxed = true) { every { isBinderAlive } returns true }
            every { isRecording } answers { Thread.sleep(5_000); true }
        }
        val dead = mockk<IRecorderService>(relaxed = true) {
            every { asBinder() } returns mockk(relaxed = true) { every { isBinderAlive } returns false }
        }
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        val started = System.nanoTime()
        assertNull(ModeSwitchGate.hostRecording(hung))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        assertEquals(false, ModeSwitchGate.hostRecording(dead))
        assertEquals(false, ModeSwitchGate.hostRecording(null))
    }

    // ---- delivery rule, every phase × target ----

    private fun verdictIn(phase: SwitchPhase, heading: PrivilegedMode, saved: Boolean?): DeliveryVerdict =
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 1, phase, heading, 10_000)
            ModeSwitchRunner.shizukuDeliveryVerdict(saved)
        }

    @Test
    fun `a switch that ends in built-in keeps a Shizuku delivery for the act's recording check, then refuses and removes`() {
        // r2 (Kotlin L2): before the teardown's recording check at the act, a delivery may be a recording host: it is held (saved mode
        // is still Shizuku), so the act reads it. From the act on, it is refused and removed.
        for (phase in listOf(SwitchPhase.GATE, SwitchPhase.TEARDOWN)) {
            assertEquals("$phase", DeliveryVerdict.ACCEPT, verdictIn(phase, PrivilegedMode.STANDALONE, saved = true))
            assertEquals("$phase unreadable", DeliveryVerdict.REFUSE_KEEP, verdictIn(phase, PrivilegedMode.STANDALONE, saved = null))
        }
        for (phase in SwitchPhase.entries - setOf(SwitchPhase.IDLE, SwitchPhase.GATE, SwitchPhase.TEARDOWN)) {
            for (saved in listOf(true, false, null)) {
                assertEquals("$phase saved=$saved", DeliveryVerdict.REFUSE_REMOVE, verdictIn(phase, PrivilegedMode.STANDALONE, saved))
            }
        }
    }

    @Test
    fun `a switch that ends in Shizuku takes only the new host, after the teardown`() {
        for (phase in listOf(SwitchPhase.GATE, SwitchPhase.TEARDOWN, SwitchPhase.RETIRING, SwitchPhase.RESTORE_TEARDOWN)) {
            assertEquals("$phase", DeliveryVerdict.REFUSE_KEEP, verdictIn(phase, PrivilegedMode.SHIZUKU, saved = true))
        }
        for (phase in listOf(SwitchPhase.BRING_UP, SwitchPhase.VOIP, SwitchPhase.RESTORE_BRING_UP)) {
            assertEquals("$phase", DeliveryVerdict.ACCEPT, verdictIn(phase, PrivilegedMode.SHIZUKU, saved = true))
            assertEquals("$phase unreadable", DeliveryVerdict.REFUSE_KEEP, verdictIn(phase, PrivilegedMode.SHIZUKU, saved = null))
        }
    }

    @Test
    fun `with no switch running the saved mode decides, and an unreadable mode never removes`() {
        assertEquals(DeliveryVerdict.ACCEPT, ModeSwitchRunner.shizukuDeliveryVerdict(true))
        assertEquals(DeliveryVerdict.REFUSE_REMOVE, ModeSwitchRunner.shizukuDeliveryVerdict(false))
        assertEquals(DeliveryVerdict.REFUSE_KEEP, ModeSwitchRunner.shizukuDeliveryVerdict(null))
    }

    @Test
    fun `an expired lease stops the switch counting, for deliveries and for keep-alive starts`() {
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, 1_000)
            now += 1_001
            assertFalse(ModeSwitchRunner.isSwitchRunning())
            assertEquals(DeliveryVerdict.ACCEPT, ModeSwitchRunner.shizukuDeliveryVerdict(true))
        }
    }

    @Test
    fun `the lease is renewed by each phase's own bound, so a switch making progress never expires`() {
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.TEARDOWN, PrivilegedMode.SHIZUKU, ModeSwitchRunner.TEARDOWN_BOUND_MS)
            now += 40_000 // a full Shizuku lock wait
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.BRING_UP, PrivilegedMode.SHIZUKU, ModeSwitchRunner.SHIZUKU_BRING_UP_BOUND_MS)
            now += 80_000
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.RESTORE_TEARDOWN, PrivilegedMode.STANDALONE, ModeSwitchRunner.TEARDOWN_BOUND_MS)
            now += 40_000
            assertTrue("160 s in, still renewed", ModeSwitchRunner.isSwitchRunning())
            now += ModeSwitchRunner.TEARDOWN_BOUND_MS // this step hangs past its own bound
            assertFalse(ModeSwitchRunner.isSwitchRunning())
        }
        assertFalse("reset in finally", ModeSwitchRunner.isSwitchRunning())
    }

    @Test
    fun `the built-in daemon is taken during a switch only in the bring-up of a transaction that ends in built-in`() {
        assertNull(ModeSwitchRunner.standaloneDeliveryAllowed())
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, 10_000)
            assertEquals(false, ModeSwitchRunner.standaloneDeliveryAllowed())
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.BRING_UP, PrivilegedMode.STANDALONE, 10_000)
            assertEquals(true, ModeSwitchRunner.standaloneDeliveryAllowed())
            ModeSwitchRunner.enterPhase(app, 1, SwitchPhase.BRING_UP, PrivilegedMode.SHIZUKU, 10_000)
            assertEquals(false, ModeSwitchRunner.standaloneDeliveryAllowed())
        }
    }

    // ---- the same rule through ShizukuBackend's real callback ----

    private fun bindAndCapture(): ServiceConnection {
        val conn = slot<ServiceConnection>()
        every { Shizuku.bindUserService(any(), capture(conn)) } returns Unit
        assertTrue(ShizukuBackend.start().ok)
        return conn.captured
    }

    private fun liveBinder(): IBinder = mockk(relaxed = true) { every { pingBinder() } returns true }

    @Test
    fun `R2-L2 - a bind started before the retire, delivered once the act has passed, is refused and removed`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val conn = bindAndCapture()
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 7, SwitchPhase.RETIRING, PrivilegedMode.STANDALONE, 10_000)
            conn.onServiceConnected(name, liveBinder())
        }
        assertFalse(RecorderConnection.isConnected)
        verify { Shizuku.unbindUserService(any(), conn, true) }
    }

    @Test
    fun `Kotlin L2 - a delivery in the gate of a switch to built-in is held for the act, never removed before it`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val conn = bindAndCapture()
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 7, SwitchPhase.GATE, PrivilegedMode.STANDALONE, 10_000)
            conn.onServiceConnected(name, liveBinder())
        }
        assertTrue(RecorderConnection.isConnected)
        verify(exactly = 0) { Shizuku.unbindUserService(any(), conn, true) }
    }

    @Test
    fun `a delivery during the teardown of a switch to Shizuku is refused without removing the record`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        val conn = bindAndCapture()
        ModeSwitchRunner.underSwitchLock {
            ModeSwitchRunner.enterPhase(app, 7, SwitchPhase.TEARDOWN, PrivilegedMode.SHIZUKU, 10_000)
            conn.onServiceConnected(name, liveBinder())
        }
        assertFalse(RecorderConnection.isConnected)
        verify { Shizuku.unbindUserService(any(), conn, false) }
        verify(exactly = 0) { Shizuku.unbindUserService(any(), conn, true) }
    }

    @Test
    fun `a refusal nulls the binding, so the next start binds at once instead of answering Already bound`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        val refused = bindAndCapture()
        refused.onServiceConnected(name, liveBinder())
        assertFalse(RecorderConnection.isConnected)

        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val next = bindAndCapture()
        assertTrue(next !== refused)
        next.onServiceConnected(name, liveBinder())
        assertTrue(RecorderConnection.isConnected)
    }

    @Test
    fun `after a switch ends (abort or throw), the phase is idle and a fresh Shizuku delivery is accepted`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        runCatching {
            ModeSwitchRunner.underSwitchLock {
                ModeSwitchRunner.enterPhase(app, 7, SwitchPhase.TEARDOWN, PrivilegedMode.STANDALONE, 10_000)
                throw IllegalStateException("thrown between phases")
            }
        }
        val conn = bindAndCapture()
        conn.onServiceConnected(name, liveBinder())
        assertTrue(RecorderConnection.isConnected)
    }
}
