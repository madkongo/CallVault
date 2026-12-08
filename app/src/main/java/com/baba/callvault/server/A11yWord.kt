/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The closed vocabulary of the accessibility-uid lines (BabApps #522). The recorder writes the lines from [com.baba.callvault.utils.safelog.templates.VoipLines]
 * with these words; the app reads them back by name ([byName]), so a word that is not here makes the line a skeleton, never a guess.
 * The printed text is the constant's name (no log key), as the path line is specified: `app-call mic path: A11Y (LIST_CONFIRMED)`.
 */
internal enum class A11yWord {
    // what was done to the list
    SET, REASSERT, REMOVE, CLEAN_STALE,

    // why
    CALL_START, APP_OBSERVER, PERIODIC_CHECK, CALL_APP_CHANGED, NEAR_SILENCED, ZERO_RUN, CALL_APP_SILENCED, BEFORE_RETAKE, GUARD, CALL_END, DAEMON_START,

    // the result
    ON, FAILED_UNREADABLE, FAILED_SETTER_THREW, FAILED_SETTER_STATUS, FAILED_NOT_STORED, REMOVED, NOT_PRESENT, NOT_REMOVED,

    // the path of the call and its reason
    A11Y, NO_LIST, QUIRK, LIST_CONFIRMED, LIST_NOT_SET, A11Y_NOT_HONOURED,

    // what the call app's capture did (watch lines)
    APPEARED, ENDED, CHANGED,

    // the guard's steps and what it could not decide
    GUARD_RELEASED_NEAR, GUARD_REOPENED, GUARD_GAVE_UP, THIRD_PARTY, CAPS_UNREADABLE, UID_UNKNOWN, RETAKE_EXPIRED, UID_MISSING, PERIODIC_CAPPED,

    // a list that cannot be touched, and the start that did not wait for it
    CLOSED, LIST_PENDING, NOT_OURS, NO_MARKER, SHELL_CAPTURE_LIVE, CAPS_NOT_READ,

    // the recorder's own uid, the marker that proves an entry is ours, a host that does not use the list, and the guard's own failed steps
    LIST_ENTRY, MARKER_FAILED, ROOT_HOST, REASSERT_FAILED, REOPEN_FAILED, REASSERT_TIMEOUT,

    // which cap of the #523 lines was reached, and the moments a track snapshot is taken
    CAP_HOLD, CAP_GUARD, CAP_ROUTE, CAP_OTHER, CAP_DIAG, FIRST_MUTE, TRACKS_UNREADABLE, TRACKS_NO_ROWS, TRACKS_CAPPED, TRACKS_LATE,

    // why the guard's read of the call app's captures gave nothing (the bounded read's own outcome)
    CAPS_BUSY, CAPS_TIMED_OUT, CAPS_THREW, CAPS_NO_VALUE,

    // which built-in microphone our near capture is routed to (the address Android gives it; any other address is never printed)
    MIC_BOTTOM, MIC_BACK, MIC_TOP, MIC_FRONT, MIC_OTHER, MIC_NONE,

    // how the live call's list is watched (BabApps #545 S1-H3): SLOW = the binder agreed with the dump at the start; FAST = the 3 s dump, and why
    WATCH_SLOW, WATCH_FAST_UNAVAILABLE, WATCH_FAST_DISAGREE, WATCH_FAST_SERVER_DIED, A11Y_SET_CHANGED, AUDIO_SERVER_DIED, CONFIG_CHANGED,

    // a flag the platform may not answer: printed as the word, never null as false
    TRUE, FALSE, NULL;

    companion object {
        fun tri(b: Boolean?): A11yWord = when (b) { true -> TRUE; false -> FALSE; null -> NULL }
        private val BY_NAME = entries.associateBy { it.name }
        fun byName(name: String): A11yWord? = BY_NAME[name]

        /** A built-in mic's address word; a Bluetooth address or any other text is [MIC_OTHER], never printed. [MIC_NONE] for no address. */
        fun micAddress(address: String?): A11yWord = when (address?.lowercase()) {
            null, "" -> MIC_NONE
            "bottom" -> MIC_BOTTOM
            "back" -> MIC_BACK
            "top" -> MIC_TOP
            "front" -> MIC_FRONT
            else -> MIC_OTHER
        }
    }
}
