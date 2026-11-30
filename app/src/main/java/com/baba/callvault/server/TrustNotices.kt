/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the user is told about the recorder's trust (W3-G13 §17.3): every refusal is named in the log AND shown.
 *
 * - A refusal (FOREIGN_SECRET, MALFORMED_SECRET, NO_SECRET_NOT_OUR_LAUNCH, NOT_HELD_PID) raises [State.blockedAt]: Home shows
 *   "A recorder that CallVault did not start tried to connect and was blocked." at most once a day ([RefusalDay]).
 * - While the fallback record stands ([State.keyChannelFailed]) Home shows the status row "The recorder started without its start key".
 *
 * The state is in memory: a refusal is told to the user while it matters, and the always-on log keeps the cause. It resets with the
 * process, which is also when a held-elsewhere refusal stops being true.
 */
object TrustNotices {

    data class State(val blockedAtMs: Long = 0L, val keyChannelFailed: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** At most one notice per day per process: the day the last one was raised. */
    object RefusalDay {
        const val MS = 24L * 60 * 60 * 1000

        /** True when a refusal at [nowMs] may raise the notice again after one raised at [lastMs] (0 = never). */
        fun mayNotice(lastMs: Long, nowMs: Long): Boolean = lastMs <= 0L || nowMs - lastMs !in 0 until MS
    }

    fun onRefused(@Suppress("UNUSED_PARAMETER") context: Context, cause: DeliveryCause, nowMs: Long = System.currentTimeMillis()) {
        if (!cause.refusal) return
        _state.value.let { cur ->
            if (RefusalDay.mayNotice(cur.blockedAtMs, nowMs)) _state.value = cur.copy(blockedAtMs = nowMs)
        }
    }

    fun onKeyChannelFailed(@Suppress("UNUSED_PARAMETER") context: Context) {
        _state.value = _state.value.copy(keyChannelFailed = true)
    }

    fun onKeyChannelCleared(@Suppress("UNUSED_PARAMETER") context: Context) {
        _state.value = _state.value.copy(keyChannelFailed = false)
    }

    internal fun forgetForTest() {
        _state.value = State()
    }
}
