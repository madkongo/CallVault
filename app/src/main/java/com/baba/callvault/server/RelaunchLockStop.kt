/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * A stop for the launcher's wait on the heavy ADB lock that is NOT a call (BabApps #496, design E2 R2-M1): the pairing refresh's relaunch of
 * the recorder carries one so that a call's arrival ends its wait at once and the relaunch never holds up a call. Unlike [BringUpDeadline] it does
 * not make the run a call's (no side hand-over, no "isCall"). Thread-local, restored on every exit; every other caller reads "never stopped".
 */
object RelaunchLockStop {
    private val NEVER: () -> Boolean = { false }
    private val stop = ThreadLocal<(() -> Boolean)?>()

    fun <T> withStop(stopWhen: () -> Boolean, block: () -> T): T {
        val previous = stop.get()
        stop.set(stopWhen)
        try {
            return block()
        } finally {
            stop.set(previous)
        }
    }

    /** This thread's stop; an unreadable stop counts as not stopped. */
    fun current(): () -> Boolean {
        val s = stop.get() ?: return NEVER
        return { runCatching { s() }.getOrDefault(false) }
    }
}
