/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.ProcessScope
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * The storage line's unproven count after retention and the size cap are switched all off, or back on (BabApps #599).
 *
 * No sweep runs while everything is off, so the stored count ([UnprovenKept]) kept the value from before, and turning the clean-up
 * back on showed it again until the next nightly run. [RetentionScheduler.apply] is the one place every switch passes through (the
 * Settings screen, a settings import, app start), so it calls [refreshAfterSwitch] when it sees one.
 *
 * - **Zero first.** Each refresh writes 0, then, while the clean-up is on, the catalogue's count now ([UnprovenCount.recordCurrent]).
 *   A read that fails leaves the 0, so the line shows no count rather than an old one; the next sweep writes the real one.
 * - **One at a time, newest wins.** Requests go to one consumer through a conflated channel: one refresh runs, the latest request
 *   waits, and each refresh reads the settings when it runs. Two quick toggles can never leave a count written for the earlier setting.
 * - **Written before it is read.** [StorageUsageReader] waits ([awaitSwitchRefresh]) for the refresh asked before it, so the first
 *   read after a switch already shows the new count.
 */
object UnprovenSwitchRefresh {
    private const val TAG = "CV:UnprovenCount"

    /** How long the storage line waits for a refresh before reading anyway (a hung catalogue read must not hide the line for ever). */
    private const val SWITCH_WAIT_MS = 10_000L

    /** The threading policy's Process scope (IO, supervised, never cancelled): the queue must outlive the screen that asked. */
    private val scope = ProcessScope.scope
    private val requests = Channel<Context>(Channel.CONFLATED)
    private val asked = AtomicLong(0L)
    private val done = MutableStateFlow(0L)

    init {
        scope.launch {
            for (context in requests) {
                // Read before the refresh: a request that arrives during it is a later number and is waited for separately.
                val upTo = asked.get()
                try {
                    refreshNow(context)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "The unproven count could not be refreshed after a switch: ${e.javaClass.simpleName}")
                } finally {
                    done.value = upTo
                }
            }
        }
    }

    /** Asks for a refresh; returns at once. Called by [RetentionScheduler.apply] on a switch between all-off and on. */
    fun refreshAfterSwitch(context: Context) {
        asked.incrementAndGet()
        requests.trySend(context.applicationContext)
    }

    /** Waits (bounded) until every refresh asked so far has run. */
    suspend fun awaitSwitchRefresh() {
        val target = asked.get()
        if (done.value >= target) return
        if (withTimeoutOrNull(SWITCH_WAIT_MS) { done.first { it >= target } } == null) {
            AppLogger.w(TAG, "The unproven count refresh took over ${SWITCH_WAIT_MS / 1000} s; reading the stored count")
        }
    }

    private suspend fun refreshNow(context: Context) {
        UnprovenKept.record(context, 0, 0L)
        if (!UnprovenCount.isCleanUpOff(context)) UnprovenCount.recordCurrent(context)
    }
}
