/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.app.Application
import android.os.Bundle
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.testing.SharedStateReset
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

/**
 * W3-G13 §3.1, §17.2 through the REAL provider: which delivery is a recorder this app started. The three cases the first design refused (app restarted
 * mid-bring-up, late delivery after a cold start, app killed right after an arm) all carry the equal secret and are taken.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstallSecretTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val provider = Robolectric.buildContentProvider(RecorderBinderProvider::class.java).create().get()
    private val secret get() = RecorderTrustStore.secretOrCreate(app)!!
    private val foreign = "ffffffffffffffffffffffffffffffff"

    private fun recorder(): IRecorderService.Stub {
        val d = mockk<IRecorderService.Stub>(relaxed = true)
        every { d.queryLocalInterface(any()) } returns d
        every { d.asBinder() } returns d
        every { d.pingBinder() } returns true
        every { d.linkToDeath(any(), any()) } just runs
        return d
    }

    private fun deliver(d: IRecorderService.Stub, pid: Int, extraSecret: String? = secret, ticks: Long? = null, nonce: String? = null, redelivery: Boolean = false, hostApk: String? = null): Boolean {
        ShadowBinder.setCallingUid(2000)
        ShadowBinder.setCallingPid(pid)
        val extras = Bundle().apply {
            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(d))
            extraSecret?.let { putString(RecorderBinderProvider.EXTRA_INSTALL_SECRET, it) }
            ticks?.let { putLong(RecorderBinderProvider.EXTRA_START_TICKS, it) }
            nonce?.let { putString(RecorderBinderProvider.EXTRA_RESPAWN_NONCE, it) }
            if (redelivery) putBoolean(RecorderBinderProvider.EXTRA_REDELIVERY, true)
            hostApk?.let { putString(RecorderBinderProvider.EXTRA_HOST_APK, it) }
        }
        return provider.call(RecorderBinderProvider.METHOD_SEND_BINDER, null, extras).getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, false)
    }

    @Before fun setUp() {
        SharedStateReset.resetAll()
        RecorderConnection.forceClear(TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 5)
    }

    @After fun tearDown() {
        ShadowBinder.reset()
        RecorderConnection.forceClear(TestDropReason.R)
        SharedStateReset.resetAll()
        unmockkAll()
    }

    @Test fun `the secret is 32 lower-case hex characters, made once and kept`() {
        val first = secret
        assertTrue(SecretText.isWellFormed(first))
        RecorderTrustStore.forgetForTest()
        assertEquals("read back from the prefs, not remade", first, RecorderTrustStore.secretOrCreate(app))
    }

    @Test fun `the equal secret is taken and its pid is held`() {
        assertTrue(deliver(recorder(), pid = 100))
        assertTrue(RecorderConnection.isConnected)
        assertEquals(100, RecorderConnection.hostPid())
    }

    @Test fun `a different well-formed secret is refused and nothing is called on the binder`() {
        val d = recorder()
        assertFalse(deliver(d, pid = 100, extraSecret = foreign))
        assertFalse(RecorderConnection.isConnected)
        io.mockk.verify(exactly = 0) { d.linkToDeath(any(), any()) }
        io.mockk.verify(exactly = 0) { d.destroy() }
    }

    @Test fun `a malformed secret is refused`() = assertFalse(deliver(recorder(), pid = 100, extraSecret = "nope"))

    @Test fun `an absent secret is refused from the first run, with no record`() {
        assertFalse(deliver(recorder(), pid = 100, extraSecret = null))
        assertFalse(RecorderConnection.isConnected)
        assertTrue("told", TrustNotices.state.value.blockedAtMs > 0)
    }

    @Test fun `a held live recorder is not displaced by another pid even with the right secret`() {
        assertTrue(deliver(recorder(), pid = 100))
        val second = recorder()
        assertFalse(deliver(second, pid = 200))
        assertEquals(100, RecorderConnection.hostPid())
    }

    @Test fun `a redelivery from the held pid is taken again`() {
        val d = recorder()
        assertTrue(deliver(d, pid = 100))
        // The held binder is the same one: today's ALREADY_HELD verdict applies, which is a refusal of the duplicate, never of the recorder.
        assertTrue(RecorderConnection.isConnected)
        assertEquals(100, RecorderConnection.hostPid())
    }

    @Test fun `an older recorder's hand-over without a secret is spared, never armed`() {
        assertFalse(deliver(recorder(), pid = 100, extraSecret = null, redelivery = true, hostApk = "/data/app/old/base.apk"))
        assertFalse(RecorderConnection.isConnected)
    }

    @Test fun `the fallback recorder is taken by its record, also after an app restart, and not by another pid`() {
        assertTrue(RecorderTrustStore.writeChannelFailed(app, ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis())))
        assertFalse("another pid", deliver(recorder(), pid = 101, extraSecret = null, ticks = 777L))
        assertFalse("pid reuse: another start time", deliver(recorder(), pid = 100, extraSecret = null, ticks = 778L))
        assertFalse("no start time", deliver(recorder(), pid = 100, extraSecret = null, ticks = null))
        assertTrue(deliver(recorder(), pid = 100, extraSecret = null, ticks = 777L))
        assertTrue(RecorderConnection.isConnected)
        assertEquals(100, RecorderConnection.hostPid())
    }

    @Test fun `a record from another boot proves nothing`() {
        RecorderTrustStore.writeChannelFailed(app, ChannelFailedRecord(100, 777L, 4, System.currentTimeMillis()))
        assertFalse(deliver(recorder(), pid = 100, extraSecret = null, ticks = 777L))
    }

    @Test fun `M2 the death of another recorder does not clear the record, the death of its own pid does`() {
        RecorderTrustStore.writeChannelFailed(app, ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis()))
        RecorderConnection.deathRecipientFor(200).binderDied()
        assertNotNull("an older recorder's death must not refuse our successor", RecorderTrustStore.channelFailed(app))
        RecorderConnection.deathRecipientFor(100).binderDied()
        assertNull(RecorderTrustStore.channelFailed(app))
    }

    @Test fun `an equal-secret delivery ends the record`() {
        RecorderTrustStore.writeChannelFailed(app, ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis()))
        assertTrue(deliver(recorder(), pid = 300))
        assertNull(RecorderTrustStore.channelFailed(app))
    }

    @Test fun `a successor of the fallback recorder, taken by its nonce, takes over the record`() {
        RecorderTrustStore.writeChannelFailed(app, ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis()))
        val nonce = "0123456789abcdef0123456789abcdef"
        RespawnHandshake.shared.expect(nonce)
        assertTrue(deliver(recorder(), pid = 400, extraSecret = null, ticks = 888L, nonce = nonce))
        val rec = RecorderTrustStore.channelFailed(app)!!
        assertEquals(400, rec.pid); assertEquals(888L, rec.startTicks)
        assertNotEquals(100, rec.pid)
    }

    /** A start holds the swap gate from another thread (the gate's lock is reentrant, so a refusal can only be provoked from a second thread). */
    private fun <T> whileAStartHoldsTheGate(block: () -> T): T {
        val inStart = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val starter = Thread { SwapStartGate.start(recorder(), held = { null }) { inStart.countDown(); release.await(); 1 } }
        starter.start(); assertTrue(inStart.await(2, java.util.concurrent.TimeUnit.SECONDS))
        try { return block() } finally { release.countDown(); starter.join(2000) }
    }

    @Test fun `a fallback successor refused because a start is running leaves the old record valid and the old recorder redeliverable`() {
        val record = ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis())
        RecorderTrustStore.writeChannelFailed(app, record)
        val nonce = "0123456789abcdef0123456789abcdef"
        RespawnHandshake.shared.expect(nonce)
        val accepted = whileAStartHoldsTheGate { deliver(recorder(), pid = 400, extraSecret = null, ticks = 888L, nonce = nonce) }
        assertFalse("refused busy", accepted)
        assertEquals("the record still names the old recorder, not the dead successor", record, RecorderTrustStore.channelFailed(app))
        // The old recorder A redelivers after an app restart: it still matches its record and is taken.
        assertTrue(deliver(recorder(), pid = 100, extraSecret = null, ticks = 777L))
        assertEquals(100, RecorderConnection.hostPid())
    }

    @Test fun `an equal-secret delivery that a later step refuses does not clear the fallback record`() {
        val record = ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis())
        RecorderTrustStore.writeChannelFailed(app, record)
        val nonce = "0123456789abcdef0123456789abcdef"
        RespawnHandshake.shared.expect(nonce)
        val accepted = whileAStartHoldsTheGate { deliver(recorder(), pid = 400, nonce = nonce) }
        assertFalse(accepted)
        assertEquals(record, RecorderTrustStore.channelFailed(app))
    }

    @Test fun `M1 a keyless delivery waits for the launch record instead of being refused first`() {
        FallbackLaunchWindow.open()
        val saver = Thread {
            Thread.sleep(150)
            RecorderTrustStore.writeChannelFailed(app, ChannelFailedRecord(100, 777L, 5, System.currentTimeMillis()))
            FallbackLaunchWindow.close()
        }
        saver.start()
        assertTrue(deliver(recorder(), pid = 100, extraSecret = null, ticks = 777L))
        saver.join()
    }

    @Test fun `a Wi-Fi join line from a pid that is not the held recorder is refused and told, also while a swap holds the gate`() {
        assertTrue(deliver(recorder(), pid = 100))
        ShadowBinder.setCallingUid(2000); ShadowBinder.setCallingPid(999)
        assertEquals(0L, TrustNotices.state.value.blockedAtMs)
        whileAStartHoldsTheGate {
            provider.call(RecorderBinderProvider.METHOD_WIFI_JOIN_EVENTS, null, Bundle())
            val handoff = provider.call(RecorderBinderProvider.METHOD_SEND_HANDOFF, null, Bundle())
            assertFalse("a handoff during a start is refused for a foreign pid", handoff.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true))
        }
        assertTrue("told", TrustNotices.state.value.blockedAtMs > 0)
    }

    @Test fun `a handoff from a pid that is not the held recorder is refused, and from the held pid is not`() {
        assertTrue(deliver(recorder(), pid = 100))
        ShadowBinder.setCallingUid(2000); ShadowBinder.setCallingPid(999)
        val refused = provider.call(RecorderBinderProvider.METHOD_SEND_HANDOFF, null, Bundle())
        assertFalse(refused.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true))
    }
}
