/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import android.view.MotionEvent
import android.widget.Toast
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.motionEventSpy
import com.baba.callvault.R
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

/**
 * Security review 2.5.2, L4: a tap on a destructive answer (Delete, Delete all, Keep all) is ignored when another app's window
 * covered ours while the finger was down (tapjacking: a see-through overlay over the button). The tap is not lost silently: a
 * short message says why, and an always-on line records it. Keep and "not now" stay usable, so a user with a screen filter can
 * still answer, or answer from the notification.
 *
 * Only FLAG_WINDOW_IS_OBSCURED counts (an untrusted window over the touched point), the same as Android's own
 * `filterTouchesWhenObscured`. FLAG_WINDOW_IS_PARTIALLY_OBSCURED is NOT used: it is set for any floating window anywhere on screen
 * (picture-in-picture, chat heads, a caller-ID card) and would block Delete for as long as one is up (round 2, M1). System UI (status bar, navigation bar) is a trusted overlay and sets neither flag.
 */
internal object ObscuredTouch {

    /** Which answer was refused, for the always-on line. */
    enum class Answer { OVERLAY_DELETE, LIST_DELETE, LIST_DELETE_ALL, LIST_KEEP_ALL, LIST_KEEP }

    fun isObscured(flags: Int): Boolean = flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0

    /**
     * The last gesture, from its DOWN to its UP: obscured when any of its events was. Main thread only (touch dispatch and the
     * click that follows run there). A click fires on the UP, after the tracker saw it.
     */
    class Tracker {
        var lastGestureObscured: Boolean = false
            private set

        fun onMotion(action: Int, flags: Int) {
            if (action == MotionEvent.ACTION_DOWN) lastGestureObscured = isObscured(flags)
            else if (isObscured(flags)) lastGestureObscured = true
        }
    }

    /** Says why the tap did nothing, and records it always-on (an enum of ours, nothing about the call). Never throws. */
    fun refuse(context: Context, answer: Answer) {
        runCatching { CallEndLog.record(context, SafeLine.of(UiLines.AFTERCALL_TAP_OBSCURED, Arg.code(answer))) }
        runCatching { Toast.makeText(context, R.string.after_call_tap_obscured, Toast.LENGTH_LONG).show() }
    }
}

/** Feeds every touch of this element to [tracker] without consuming it (Compose has no `filterTouchesWhenObscured`). */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.trackObscured(tracker: ObscuredTouch.Tracker): Modifier =
    motionEventSpy { tracker.onMotion(it.actionMasked, it.flags) }
