/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.view.MotionEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Security review 2.5.2, L4: a gesture any part of which arrived under another app's window counts as obscured. */
class ObscuredTouchTest {

    @Test
    fun `only a window over the touched point counts, a clean touch does not`() {
        assertTrue(ObscuredTouch.isObscured(MotionEvent.FLAG_WINDOW_IS_OBSCURED))
        assertFalse(ObscuredTouch.isObscured(0))
    }

    @Test
    fun `a window elsewhere on screen (picture-in-picture, chat head) does not block a tap`() {
        // Security review 2.5.2 round 2, M1: the partial flag is set for any floating window, wherever it sits.
        assertFalse(ObscuredTouch.isObscured(MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED))
        val tracker = ObscuredTouch.Tracker()
        tracker.onMotion(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        tracker.onMotion(MotionEvent.ACTION_UP, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertFalse(tracker.lastGestureObscured)
    }

    @Test
    fun `an obscured down or up marks the gesture, and the next clean down clears it`() {
        val tracker = ObscuredTouch.Tracker()
        tracker.onMotion(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        tracker.onMotion(MotionEvent.ACTION_UP, 0)
        assertTrue(tracker.lastGestureObscured)

        tracker.onMotion(MotionEvent.ACTION_DOWN, 0)
        assertFalse(tracker.lastGestureObscured)
        tracker.onMotion(MotionEvent.ACTION_UP, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        assertTrue("an obscured up counts too", tracker.lastGestureObscured)
    }

    @Test
    fun `the row Keep has its own refused-answer name for the always-on line`() {
        // Round 2, LOW: the row's Keep gets the same guard as Keep all.
        assertTrue(ObscuredTouch.Answer.entries.map { it.name }.contains("LIST_KEEP"))
    }
}
