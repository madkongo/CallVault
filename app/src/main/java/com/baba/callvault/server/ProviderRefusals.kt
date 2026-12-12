/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Process

/**
 * The memo behind the provider's refusal line (W3-G13 §2.4, N2-094): which refused calls are written to the always-on log.
 *
 * A caller that keeps calling must not fill the log, and a caller's uid or method name must never reach it (the method string
 * is whatever the caller chose, so it can carry anything). So a refused uid is counted, and a line is due at its 1st, 2nd,
 * 4th, 8th … refusal. At most [MAX_UIDS] uids are counted per process; the first refusal from a uid beyond that gives one
 * [Decision.MoreCallers] and nothing after it. Per process: a restart starts the counts again, which bounds a line to one per
 * power of two per uid per process.
 *
 * Note: with the manifest's `android:permission` on the provider, a normal app is refused by Android before our process
 * starts, so this line is written only for a caller that holds that permission but is not one we trust, or when the
 * permission is dropped (W3-G13 §12.2).
 */
class ProviderRefusals {

    /** Who was refused. The uid itself is never kept in a line, only its class. */
    enum class CallerClass { ANOTHER_APP, SHELL, ROOT }

    sealed interface Decision {
        /** Write the line for [callerClass], [knownMethod] and the uid's [count] so far. */
        data class Line(val callerClass: CallerClass, val knownMethod: Boolean, val count: Int) : Decision

        /** The uid cap was reached; written once per process. */
        data object MoreCallers : Decision

        /** Nothing to write for this refusal. */
        data object Quiet : Decision
    }

    private val counts = HashMap<Int, Int>()
    private var toldMore = false

    @Synchronized
    fun note(uid: Int, knownMethod: Boolean): Decision {
        val before = counts[uid]
        if (before == null && counts.size >= MAX_UIDS) {
            if (toldMore) return Decision.Quiet
            toldMore = true
            return Decision.MoreCallers
        }
        val count = (before ?: 0) + 1
        counts[uid] = count
        return if (isPowerOfTwo(count)) Decision.Line(classOf(uid), knownMethod, count) else Decision.Quiet
    }

    /** Test isolation only: forgets every count. */
    @Synchronized
    internal fun resetForTest() {
        counts.clear()
        toldMore = false
    }

    companion object {
        /** At most this many refused uids are counted per process. */
        const val MAX_UIDS = 16

        private const val ROOT_UID = 0

        /** The process-wide memo the provider uses. */
        val shared = ProviderRefusals()

        fun classOf(uid: Int): CallerClass = when (uid) {
            ROOT_UID -> CallerClass.ROOT
            Process.SHELL_UID -> CallerClass.SHELL
            else -> CallerClass.ANOTHER_APP
        }

        private fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0
    }
}
