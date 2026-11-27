/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * A start after the call's audio already existed (G03 design §5.1, #249, M8; in G03-A since round 2, A1-1).
 *
 * The loopback policy only captures a call-voice track created AFTER it registered: routing is fixed when a track is
 * created (RecorderServiceImpl's refusal comment; memory voip-arming-cannot-be-retried, measured in the 2026-07 spike). A
 * start whose every live call-voice player predates the arm would therefore record the near side only. That start is
 * refused (TOO_LATE), never recorded one-sided. TOO_LATE needs PROOF: a readable arm snapshot and a readable live list in
 * which every player is in the snapshot. Anything unknown starts; if that start turns out one-sided, G02's verdict says so.
 */
internal object LateStartCheck {

    enum class Verdict { OK, TOO_LATE }

    /**
     * [snapshot]: the call-voice player interface ids live when the policy registered, read just before it; null when that
     * read failed. [live]: the call-voice players live now; null when that read failed or timed out.
     */
    fun verdict(snapshot: Set<Int>?, live: Set<Int>?): Verdict = when {
        snapshot == null || live == null -> Verdict.OK
        live.isEmpty() -> Verdict.OK
        live.all { it in snapshot } -> Verdict.TOO_LATE
        else -> Verdict.OK
    }

    /** The arm snapshot's life: taken just before a real registration, kept on a repeat arm, dropped at disarm. */
    class ArmState {
        @Volatile var snapshot: Set<Int>? = null
            private set

        /**
         * [readPlayers] runs BEFORE [register] (M8), so a track created during the registration is not in the snapshot and its
         * start is OK. A repeat arm ([alreadyArmed]) registers nothing and keeps the old snapshot. A refused registration keeps
         * none. A read that throws is a null snapshot (always starts).
         */
        @Synchronized
        fun arm(readPlayers: () -> Set<Int>?, register: () -> Boolean, alreadyArmed: Boolean = false): Boolean {
            if (alreadyArmed) return true
            val before = runCatching(readPlayers).getOrNull()
            if (!register()) return false
            snapshot = before
            return true
        }

        @Synchronized
        fun disarmed() { snapshot = null }
    }
}
