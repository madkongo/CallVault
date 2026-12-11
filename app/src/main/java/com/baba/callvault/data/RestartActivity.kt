/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.app.Activity
import android.os.Bundle
import android.os.Process
import android.os.Handler
import android.os.Looper

/**
 * No UI. Runs in the `:restart` process (see [RestartHandoff]): ends the old process, waits until it is gone, starts MainActivity, finishes. A plain
 * [Activity], so it loads no AppCompat, no database, no preferences and no Room; CallVaultApplication returns before its start-up.
 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Re-created mid-poll (a config change, a process restore): the first instance already ended the old pid and polls; a second
        // begin() would log NOT_OURS for the dead pid and a second poller could start MainActivity again (G17C-L6).
        if (savedInstanceState != null) return finish()
        // No blocking wait on the main thread: the old process is ended here, then a main-thread Handler looks every
        // WAIT_STEP_MS (3 s at most) until it is gone, starts MainActivity and finishes.
        val handover = RestartHandoff.Handover(
            intent, Process.myPid(), Process.myUid(), packageName,
            running = { RestartHandoff.runningProcs(this) },
            end = { RestartHandoff.endProcess(it) },
            startMain = { startActivity(it) },
        )
        val first = runCatching { handover.begin() }
        if (first.isFailure || first.getOrNull() != null) return finishWith(first.getOrNull() ?: RestartHandoff.Outcome.START_FAILED)
        val handler = Handler(Looper.getMainLooper())
        val look = object : Runnable {
            override fun run() {
                val outcome = runCatching { handover.poll() }
                val done = if (outcome.isFailure) RestartHandoff.Outcome.START_FAILED else outcome.getOrNull()
                if (done == null) handler.postDelayed(this, RestartHandoff.WAIT_STEP_MS) else finishWith(done)
            }
        }
        handler.postDelayed(look, RestartHandoff.WAIT_STEP_MS)
    }

    /** This process starts no log (it must initialise nothing): a hand-over that did not end in a start goes to logcat and to the marker file. */
    private fun finishWith(outcome: RestartHandoff.Outcome) {
        if (outcome != RestartHandoff.Outcome.STARTED) {
            RestartHandoff.writeOutcome(this, outcome)
            android.util.Log.w("CV:RestartActivity", "restart hand-over: ${outcome.name}")
        }
        finish()
    }
}
