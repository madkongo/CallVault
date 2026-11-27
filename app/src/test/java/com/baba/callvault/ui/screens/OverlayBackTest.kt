/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.os.Looper
import android.telephony.TelephonyManager
import android.view.KeyEvent
import android.view.View
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * #308 (BabApps #441, G11-D): on Android 16 with targetSdk 36 Back reaches the pop-up only as an OnBackInvokedCallback on
 * its own window. The callback and the old key path may both deliver; the pop-up must close once and ask once.
 * The callback is unregistered before the window leaves the window manager, on every way out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class OverlayBackTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"

    /** A stand-in for the window's dispatcher that remembers what was registered and whether the view was still attached. */
    private class FakeDispatcher(private val refuse: Boolean = false) : OnBackInvokedDispatcher {
        var view: View? = null
        val live = mutableListOf<OnBackInvokedCallback>()
        var registers = 0
        var unregisters = 0
        val attachedAtUnregister = mutableListOf<Boolean>()
        override fun registerOnBackInvokedCallback(priority: Int, callback: OnBackInvokedCallback) {
            if (refuse) throw IllegalStateException("refused")
            registers++
            live += callback
        }
        override fun unregisterOnBackInvokedCallback(callback: OnBackInvokedCallback) {
            unregisters++
            attachedAtUnregister += view?.isAttachedToWindow == true
            live.remove(callback)
        }
    }

    private var asks = 0
    private val defaultDispatcherOf = AfterCallOverlay.backDispatcherOf
    private val defaultAsk = AfterCallOverlay.askByNotification

    @Before
    fun setUp() {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        AfterCallOverlay.askByNotification = { asks++ }
        setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    @After
    fun tearDown() {
        AfterCallOverlay.close()
        idle()
        AfterCallOverlay.backDispatcherOf = defaultDispatcherOf
        AfterCallOverlay.askByNotification = defaultAsk
        setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    private fun showWith(dispatcher: FakeDispatcher?): FakeDispatcher? {
        AfterCallOverlay.backDispatcherOf = { view -> dispatcher?.also { it.view = view } }
        AfterCallDecisions.hold(context, name, "content://test/$name".toUri(), "audio/ogg", isVoip = false)
        AfterCallOverlay.show(context)
        idle()
        assertTrue(AfterCallOverlay.isShowing)
        return dispatcher
    }

    @Test
    fun `the window registers one back callback once it is on the screen`() {
        val dispatcher = showWith(FakeDispatcher())!!
        assertEquals(1, dispatcher.registers)
        assertEquals(1, dispatcher.live.size)
    }

    @Test
    fun `Back by callback and by key together close once and ask once`() {
        val dispatcher = showWith(FakeDispatcher())!!
        val root = assertNotNullView(dispatcher)
        dispatcher.live.single().onBackInvoked()
        root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        idle()
        assertFalse(AfterCallOverlay.isShowing)
        assertEquals(1, asks)
    }

    @Test
    fun `Back by key twice asks once`() {
        val dispatcher = showWith(FakeDispatcher())!!
        val root = assertNotNullView(dispatcher)
        root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        idle()
        assertFalse(AfterCallOverlay.isShowing)
        assertEquals(1, asks)
    }

    @Test
    fun `Back by callback unregisters it while the window is still attached`() {
        val dispatcher = showWith(FakeDispatcher())!!
        dispatcher.live.single().onBackInvoked()
        idle()
        assertEquals(1, dispatcher.unregisters)
        assertEquals(listOf(true), dispatcher.attachedAtUnregister)
        assertTrue(dispatcher.live.isEmpty())
    }

    @Test
    fun `a plain close unregisters before the window is removed`() {
        val dispatcher = showWith(FakeDispatcher())!!
        AfterCallOverlay.close()
        idle()
        assertEquals(1, dispatcher.unregisters)
        assertEquals(listOf(true), dispatcher.attachedAtUnregister)
        assertEquals(0, asks)
    }

    @Test
    fun `stepping aside for a call unregisters first, and coming back registers again, never two at once`() {
        val dispatcher = showWith(FakeDispatcher())!!
        setCallState(TelephonyManager.CALL_STATE_OFFHOOK)
        advance(600)
        assertEquals(1, dispatcher.unregisters)
        assertEquals(listOf(true), dispatcher.attachedAtUnregister)
        assertTrue(dispatcher.live.isEmpty())

        setCallState(TelephonyManager.CALL_STATE_IDLE)
        advance(600)
        assertEquals(2, dispatcher.registers)
        assertEquals(1, dispatcher.live.size)
    }

    @Test
    fun `with no dispatcher the key path still closes and asks once`() {
        var root: View? = null
        AfterCallOverlay.backDispatcherOf = { view -> root = view; null }
        AfterCallDecisions.hold(context, name, "content://test/$name".toUri(), "audio/ogg", isVoip = false)
        AfterCallOverlay.show(context)
        idle()
        assertTrue(AfterCallOverlay.isShowing)
        assertNotNull(root)
        root!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        idle()
        assertFalse(AfterCallOverlay.isShowing)
        assertEquals(1, asks)
    }

    @Test
    fun `a dispatcher that refuses the callback leaves the window up and the key path working`() {
        val dispatcher = showWith(FakeDispatcher(refuse = true))!!
        assertTrue(AfterCallOverlay.isShowing)
        val root = assertNotNullView(dispatcher)
        root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        idle()
        assertFalse(AfterCallOverlay.isShowing)
        assertEquals(1, asks)
        // Never registered, so nothing to unregister.
        assertEquals(0, dispatcher.unregisters)
    }

    @Test
    fun `an outside tap and a Back together ask once`() {
        val dispatcher = showWith(FakeDispatcher())!!
        val callback = dispatcher.live.single() // a Back already in flight when the card's onDismiss runs
        AfterCallOverlay.closeUnanswered(context) // what the card's onDismiss calls
        callback.onBackInvoked()
        idle()
        assertEquals(1, asks)
    }

    private fun assertNotNullView(dispatcher: FakeDispatcher): View {
        assertNotNull("the dispatcher lookup was never given the window's view", dispatcher.view)
        return dispatcher.view!!
    }

    private fun setCallState(state: Int) {
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(state)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        idle()
    }
}
