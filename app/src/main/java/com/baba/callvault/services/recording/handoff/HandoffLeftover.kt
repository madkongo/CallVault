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
    enum class Decision { NOTHING_HELD, LIVE_SESSION, CALL_ACTIVE, RELEASE }

    fun decide(holdsAnything: Boolean, isLive: Boolean, isStopping: Boolean, hasPendingTarget: Boolean, callActive: Boolean): Decision = when {
        !holdsAnything -> Decision.NOTHING_HELD
        callActive -> Decision.CALL_ACTIVE
        hasPendingTarget -> Decision.LIVE_SESSION
        isLive && !isStopping -> Decision.LIVE_SESSION
        else -> Decision.RELEASE
    }
}
