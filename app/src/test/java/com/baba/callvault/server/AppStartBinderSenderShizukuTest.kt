/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G05 §4.1 (#397): the Shizuku host registers the owner watch, and its wake step touches the provider instead of handing the app
 * its binder. The first test builds the real [RecorderUserService] (the class Shizuku instantiates), so a registration that is not
 * wired in its constructors cannot pass.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppStartBinderSenderShizukuTest {

    @After
    fun tearDown() {
        AppStartBinderSender.resetForTest()
        unmockkAll()
    }

    @Test
    fun `the Shizuku host's constructor with a Context registers the owner watch with the touch strategy`() {
        RecorderUserService(ApplicationProvider.getApplicationContext())
        assertEquals(AppStartBinderSender.WakeStrategy.TOUCH_PROVIDER, AppStartBinderSender.watchStrategy())
    }

    @Test
    fun `registering the Shizuku host reports success and keeps the touch strategy`() {
        val binder = mockk<IBinder>(relaxed = true)
        assertTrue(AppStartBinderSender.registerShizukuHost(binder, "auth", "/a.apk", { false }, {}))
        assertEquals(AppStartBinderSender.WakeStrategy.TOUCH_PROVIDER, AppStartBinderSender.watchStrategy())
    }

    @Test
    fun `the touch strategy wakes the app by touching the provider and hands no binder over`() {
        mockkObject(BinderDelivery)
        every { BinderDelivery.touchProvider("auth") } returns true
        every { BinderDelivery.redeliverBinderToApp(any(), any(), any()) } returns true
        val binder = mockk<IBinder>(relaxed = true)

        assertTrue(AppStartBinderSender.wakeApp(binder, "auth", "/a.apk", AppStartBinderSender.WakeStrategy.TOUCH_PROVIDER))

        verify(exactly = 1) { BinderDelivery.touchProvider("auth") }
        verify(exactly = 0) { BinderDelivery.redeliverBinderToApp(any(), any(), any()) }
    }

    @Test
    fun `the standalone host still hands its binder over`() {
        mockkObject(BinderDelivery)
        every { BinderDelivery.touchProvider(any()) } returns true
        every { BinderDelivery.redeliverBinderToApp(any(), any(), any()) } returns true
        val binder = mockk<IBinder>(relaxed = true)

        assertTrue(AppStartBinderSender.wakeApp(binder, "auth", "/a.apk", AppStartBinderSender.WakeStrategy.SEND_BINDER))

        verify(exactly = 1) { BinderDelivery.redeliverBinderToApp(binder, "auth", "/a.apk") }
        verify(exactly = 0) { BinderDelivery.touchProvider(any()) }
    }

    @Test
    fun `a touch that finds no provider is a failed wake, not a throw`() {
        mockkObject(BinderDelivery)
        every { BinderDelivery.touchProvider(any()) } returns false
        val binder = mockk<IBinder>(relaxed = true)
        assertFalse(AppStartBinderSender.wakeApp(binder, "auth", "/a.apk", AppStartBinderSender.WakeStrategy.TOUCH_PROVIDER))
        assertNotNull(binder)
    }

    private fun countingTouch(touches: IntArray, result: Boolean = true) =
        OwnerWatchTouch(isAppStopped = { false }, touch = { touches[0]++; result }, post = { it() }, say = {})

    @Test
    fun `a client call on the Shizuku host with no watched provider asks for a touch`() {
        val touches = intArrayOf(0)
        AppStartBinderSender.installOwnerTouchForTest(countingTouch(touches))

        AppStartBinderSender.noteClientCall()

        assertEquals(1, touches[0])
    }

    @Test
    fun `a failing touch is not retried on every client call`() {
        val touches = intArrayOf(0)
        AppStartBinderSender.installOwnerTouchForTest(countingTouch(touches, result = false))

        repeat(50) { AppStartBinderSender.noteClientCall() }

        assertEquals("bounded per app death, not one activity-manager call per client transaction", OwnerWatchTouch.MAX_TOUCHES_PER_DEATH, touches[0])
    }

    @Test
    fun `the standalone host has no touch and a client call asks for nothing`() {
        AppStartBinderSender.resetForTest()

        AppStartBinderSender.noteClientCall()

        assertEquals(null, AppStartBinderSender.watchStrategy())
    }
}
