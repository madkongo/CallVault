/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The one more start a call gets after a TOO_LATE refusal (G03 design §5.1): an app that rebuilds its call-voice track
 * (a new player, created after the arm) is capturable, so the detector starts once more when the call-voice player count
 * rises above its lowest point since the refusal; the recorder's LateStartCheck judges that start again. At most ONE extra
 * start per episode, so an app that keeps rebuilding tracks can never cause a start loop. Main thread only.
 */
internal class ExtraStartGate {

    private var episode = 0
    private var lowest = 0
    private var armed = false

    /** Episodes whose one extra start was used; only the current one matters, so one id is enough. */
    private var usedFor = 0

    /** The call [episode] was refused as TOO_LATE with [vcPlayers] call-voice players live. */
    fun onTooLate(episode: Int, vcPlayers: Int) {
        if (usedFor == episode) return   // the extra start was already given; a second refusal never re-arms it
        this.episode = episode
        lowest = vcPlayers
        armed = true
    }

    /** A playback change in [episode] with [vcPlayers] live: true exactly once, when a new player appeared after the refusal. */
    fun onPlayback(episode: Int, vcPlayers: Int): Boolean {
        if (!armed || episode != this.episode) return false
        if (vcPlayers < lowest) { lowest = vcPlayers; return false }
        if (vcPlayers == lowest) return false
        armed = false
        usedFor = episode
        return true
    }

    fun clear() {
        armed = false
        episode = 0
    }
}
