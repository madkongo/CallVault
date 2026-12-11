/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The pop-up window's way in and out: it goes away by itself when nothing is waiting any more. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class AfterCallOverlayTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"

    @Before
    fun setUp() {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
    }

    @After
    fun tearDown() {
        AfterCallOverlay.close()
        idle()
    }

    @Test
    fun `it opens over a waiting recording and closes once that is answered`() {
        AfterCallDecisions.hold(context, name, "content://test/$name".toUri(), "audio/ogg", isVoip = false)

        AfterCallOverlay.show(context)
        idle()
        assertTrue(AfterCallOverlay.isShowing)

        AfterCallDecisions.release(context, name)
        waitUntil { !AfterCallOverlay.isShowing }
        assertFalse(AfterCallOverlay.isShowing)
    }

    @Test
    fun `it does not stay up when nothing is waiting`() {
        AfterCallOverlay.show(context)
        waitUntil { !AfterCallOverlay.isShowing }
        assertFalse(AfterCallOverlay.isShowing)
    }

    /** A context whose window service cannot be had: the pop-up's window cannot be built (G11-D G2). */
    private class NoWindowContext(base: Context) : android.content.ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? =
            if (name == Context.WINDOW_SERVICE) throw IllegalStateException("no window service") else super.getSystemService(name)
    }

    @Test
    fun `a window that cannot be built closes and asks by notification exactly once`() {
        val asked = mutableListOf<Context>()
        val original = AfterCallOverlay.askByNotification
        AfterCallOverlay.askByNotification = { asked += it }
        try {
            AfterCallOverlay.show(NoWindowContext(context))
            idle()
            // A late Back or outside tap finds no window and asks nothing more.
            AfterCallOverlay.closeUnanswered(context)
            idle()
        } finally {
            AfterCallOverlay.askByNotification = original
        }

        assertFalse("no window is left up", AfterCallOverlay.isShowing)
        assertEquals("one ask, no more", 1, asked.size)
    }

    @Test
    fun `a ringing or active carrier call is a call even when the audio mode is normal`() {
        assertTrue(AfterCallOverlay.isCallInProgress(TelephonyManager.CALL_STATE_RINGING, AudioManager.MODE_NORMAL, false))
        assertTrue(AfterCallOverlay.isCallInProgress(TelephonyManager.CALL_STATE_OFFHOOK, AudioManager.MODE_NORMAL, false))
    }

    @Test
    fun `a recorded app call in normal mode is a call`() {
        assertTrue(AfterCallOverlay.isCallInProgress(TelephonyManager.CALL_STATE_IDLE, AudioManager.MODE_NORMAL, true))
    }

    @Test
    fun `an app call mode is a call and a quiet phone is not`() {
        assertTrue(AfterCallOverlay.isCallInProgress(TelephonyManager.CALL_STATE_IDLE, AudioManager.MODE_IN_COMMUNICATION, false))
        assertFalse(AfterCallOverlay.isCallInProgress(TelephonyManager.CALL_STATE_IDLE, AudioManager.MODE_NORMAL, false))
    }

    @Test
    fun `aside on weak evidence for longer than the limit hands the question to the notification`() {
        val limit = AfterCallOverlay.WEAK_EVIDENCE_ASIDE_LIMIT_MS
        assertFalse(AfterCallOverlay.shouldHandToNotification(asideForMs = limit - 1, audioModeIsCall = false))
        assertTrue(AfterCallOverlay.shouldHandToNotification(asideForMs = limit, audioModeIsCall = false))
    }

    @Test
    fun `a call audio mode keeps the pop-up aside however long the call lasts`() {
        assertFalse(AfterCallOverlay.shouldHandToNotification(asideForMs = 3_600_000L, audioModeIsCall = true))
    }

    @Test
    fun `the weak evidence limit is minutes, not the day-long clock`() {
        assertTrue(AfterCallOverlay.WEAK_EVIDENCE_ASIDE_LIMIT_MS in 60_000L..600_000L)
    }

    private fun shownWith(appLockOn: Boolean): String {
        val original = AfterCallOverlay.isAppLockOn
        AfterCallOverlay.isAppLockOn = { appLockOn }
        try {
            AfterCallDecisions.hold(context, name, "content://test/$name".toUri(), "audio/ogg", isVoip = false)
            AfterCallOverlay.show(context)
            waitUntil { AfterCallOverlay.shownSubtitleForTest() != null }
            return AfterCallOverlay.shownSubtitleForTest().orEmpty()
        } finally {
            AfterCallOverlay.isAppLockOn = original
        }
    }

    @Test
    fun `with the app lock on the pop-up names nobody, neither the person nor the number`() {
        // Security review 2.5.2, E9: the card is drawn outside the app, before any unlock.
        val shown = shownWith(appLockOn = true)
        assertFalse(shown, shown.filter { it.isDigit() }.contains("1234567"))
        assertTrue(shown, shown.startsWith(context.getString(com.baba.callvault.R.string.after_call_popup_call)))
    }

    @Test
    fun `with the app lock off the pop-up still says who called`() {
        val shown = shownWith(appLockOn = false)
        assertTrue(shown, shown.filter { it.isDigit() }.contains("1234567"))
    }

    @Test
    fun `with the app lock on the question notification names nobody either`() {
        val title = com.baba.callvault.services.recording.aftercall.AfterCallText.notificationTitle(context, name, 0L, hideWho = true)
        assertFalse(title, title.filter { it.isDigit() }.contains("1234567"))
        val named = com.baba.callvault.services.recording.aftercall.AfterCallText.notificationTitle(context, name, 0L)
        assertTrue(named, named.filter { it.isDigit() }.contains("1234567"))
    }

    private fun touch(action: Int, flags: Int): android.view.MotionEvent {
        val props = arrayOf(android.view.MotionEvent.PointerProperties().apply { id = 0 })
        val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply { x = 10f; y = 10f })
        return android.view.MotionEvent.obtain(0L, 0L, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, 0, flags)
    }

    @Test
    fun `a touch under another app's window is noted by the pop-up, so its Delete is refused`() {
        // Security review 2.5.2, L4: tapjacking over the overlay's Delete.
        AfterCallDecisions.hold(context, name, "content://test/$name".toUri(), "audio/ogg", isVoip = false)
        AfterCallOverlay.show(context)
        waitUntil { AfterCallOverlay.rootForTest() != null }
        val root = AfterCallOverlay.rootForTest()!!

        root.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED))
        assertFalse("a window elsewhere does not block (round 2, M1)", AfterCallOverlay.lastGestureObscuredForTest())
        root.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.FLAG_WINDOW_IS_OBSCURED))
        assertTrue(AfterCallOverlay.lastGestureObscuredForTest())
        root.dispatchTouchEvent(touch(android.view.MotionEvent.ACTION_DOWN, 0))
        assertFalse("a clean touch is accepted again", AfterCallOverlay.lastGestureObscuredForTest())
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The refresh reads on Dispatchers.IO and lands on the main looper; give it a bounded moment. */
    private fun waitUntil(condition: () -> Boolean) {
        repeat(50) {
            idle()
            if (condition()) return
            Thread.sleep(20)
        }
    }
}
