/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * W3-G07 §5.2 (H2) through the REAL [AppStartBinderSender]: the death recipient is captured from the provider binder the sender links to,
 * then fired, so the order "OrphanWatch before the idle wake" is the production wiring, not a hand-set state.
 */
class OrphanBeforeIdleWakeTest {

    private val recording = AtomicBoolean(false)
    private val recipients = mutableListOf<IBinder.DeathRecipient>()
    private val idleEnvs = mutableListOf<IdleDeathReturn.Env>()

    @Before
    fun setUp() {
        AppStartBinderSender.resetForTest()
        IdleDeathReturn.forgetForTest()
        AppStartBinderSender.idleReturnForTest = { idleEnvs += it }
    }

    @After
    fun tearDown() {
        recording.set(false)
        AppStartBinderSender.resetForTest()
        IdleDeathReturn.forgetForTest()
    }

    private fun provider(): IBinder = mockk<IBinder>(relaxed = true).also { b ->
        every { b.linkToDeath(any(), any()) } answers { recipients += firstArg<IBinder.DeathRecipient>() }
    }

    private fun registerStandalone(apkPath: String = "/a.apk") {
        // The uid observer cannot register on a JVM (no activity manager); the death watch is registered before it and is what these tests use.
        AppStartBinderSender.register(mockk(relaxed = true), "auth", apkPath, { recording.get() }, {})
        val deliverProvider = BinderDelivery.onProviderBinder
        assertNotNull("the death watch hooks provider deliveries", deliverProvider)
        deliverProvider!!.invoke(provider())
        assertEquals(1, recipients.size)
    }

    @Test
    fun `an idle death starts the idle return and a death while recording never does`() {
        registerStandalone()
        recipients.last().binderDied()
        assertEquals("the idle branch ran once", 1, idleEnvs.size)

        // The app is back (a new provider binder), then it dies while a recording runs: the orphan watch owns that, not the idle branch.
        BinderDelivery.onProviderBinder!!.invoke(provider())
        recording.set(true)
        recipients.last().binderDied()
        recording.set(false) // ends the orphan watch's loop at its first tick
        assertEquals("no idle wake for a death while recording", 1, idleEnvs.size)
    }

    @Test
    fun `a recording that starts before the deadline drops the idle wake`() {
        registerStandalone()
        recipients.last().binderDied()
        val env = idleEnvs.single()
        assertTrue(env.isCurrent())
        recording.set(true)
        assertTrue("the idle env reads the live recording state the verdict drops on", env.isRecording())
        assertEquals(AppDeathRedelivery.IdleVerdict.RECORDING, AppDeathRedelivery.idleVerdict(env.isCurrent(), env.isRecording(), false, false, 0, 0))
    }

    @Test
    fun `a second death makes the first idle wake stale`() {
        registerStandalone()
        recipients.last().binderDied()
        val first = idleEnvs.single()
        BinderDelivery.onProviderBinder!!.invoke(provider())
        recipients.last().binderDied()
        assertEquals(2, idleEnvs.size)
        assertFalse("one re-delivering path per generation", first.isCurrent())
        assertTrue(idleEnvs.last().isCurrent())
        assertFalse("its waits end at once", first.sleep(60_000L))
    }

    @Test
    fun `the idle env's apkGone reads the registered apk path through the real sender (G04-D2 2_11)`() {
        registerStandalone() // registered with "/a.apk", which does not exist: this recorder's apk is gone
        recipients.last().binderDied()
        assertTrue(idleEnvs.single().apkGone())
    }

    @Test
    fun `the idle env's apkGone is false while the registered apk still exists`() {
        val apk = java.io.File.createTempFile("base", ".apk")
        try {
            registerStandalone(apk.path)
            recipients.last().binderDied()
            assertFalse(idleEnvs.single().apkGone())
        } finally {
            apk.delete()
        }
    }

    @Test
    fun `the Shizuku host's idle death runs the return only for a phone kill (BabApps 533)`() {
        AppStartBinderSender.registerShizukuHost(mockk(relaxed = true), "auth", "/a.apk", { false }, {})
        val provider = provider()
        BinderDelivery.onProviderBinder!!.invoke(provider)
        recipients.last().binderDied()
        val env = idleEnvs.single()
        assertTrue("the Shizuku host brings the app back only after a phone kill", env.oemOnly())
        val read = env.readExit()
        assertFalse("the exit read is unreadable on a JVM, never a throw", read.readable)
        assertEquals("and it says why: no package to read", listOf(ExitInfoRead.Outcome.PACKAGE_UNRESOLVED), read.attempts.map { it.outcome })
    }

    @Test
    fun `the standalone host's idle return is not phone-kill-only`() {
        registerStandalone()
        recipients.last().binderDied()
        assertFalse(idleEnvs.single().oemOnly())
    }
}
