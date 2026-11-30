/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import com.baba.callvault.ProcessScope
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The lane of the settings history's durable writes (G12-A2, design W3-G12 §3.2): every write is a prefs commit, run off the main
 * thread on ONE single-lane IO dispatcher (a parallelism-1 view of Dispatchers.IO, like PendingNoteWrites), in the order it was asked
 * for, never dropped while the process lives. The main thread only hands work over and never waits. A write that failed or was not
 * committed is one always-on line, never silent.
 */
object HistoryWrites {

    private val lane = Dispatchers.IO.limitedParallelism(1)

    @Volatile private var last: Job? = null

    /** Runs [write] on the lane. [write] returns whether its commit landed. */
    fun post(context: Context, write: () -> Boolean) {
        val app = context.applicationContext
        last = ProcessScope.scope.launch(lane) {
            runCatchingSuspend { write() }
                .onSuccess { if (!it) CallEndLog.decision(app, SafeLine.of(DecisionLines.HISTORY_WRITE_REFUSED)) }
                .onFailure { CallEndLog.decision(app, SafeLine.of(DecisionLines.HISTORY_WRITE_FAILED, Arg.failure(it))) }
        }
    }

    /** The newest posted write, for a test to join. */
    internal fun lastForTest(): Job? = last

    internal fun forgetForTest() { last = null }
}
