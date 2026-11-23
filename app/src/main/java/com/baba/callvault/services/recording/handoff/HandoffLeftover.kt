/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

/**
 * When the app may drop a handoff capture it still holds (the IAudioRecord proxy and the cblk mapping). After a bad call
 * the app can keep them, and then releasing the recorder's own record frees nothing: the native track lives on under the
 * app's reference and the microphone op with it (stuck-mic heal, GitHub #92). A live session's is never touched.
 */
object HandoffLeftover {
    enum class Decision {
        NOTHING_HELD,

        /** A session still being established. */
        LIVE_SESSION,

        /** Any call or recording signal: nothing is touched. */
        CALL_ACTIVE,

        /** A finished session's leftovers: drop them. */
        RELEASE,

        /** The session says it is live but no call signal and no recording notice exists: a drain nobody owns. Stop it. */
        STOP_STALE_LIVE,
    }

    fun decide(holdsAnything: Boolean, isLive: Boolean, isStopping: Boolean, hasPendingTarget: Boolean, callActive: Boolean): Decision = when {
        !holdsAnything -> Decision.NOTHING_HELD
        callActive -> Decision.CALL_ACTIVE
        hasPendingTarget -> Decision.LIVE_SESSION
        isLive && !isStopping -> Decision.STOP_STALE_LIVE
        else -> Decision.RELEASE
    }
}
