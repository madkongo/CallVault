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

/**
 * No UI. Runs in the `:restart` process (see [RestartHandoff]): ends the old process, waits until it is gone, starts MainActivity, finishes. A plain
 * [Activity], so it loads no AppCompat, no database, no preferences and no Room; CallVaultApplication returns before its start-up.
 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val outcome = runCatching {
            RestartHandoff.run(
                intent, Process.myPid(), Process.myUid(), packageName,
                running = { RestartHandoff.runningProcs(this) },
                end = { RestartHandoff.endProcess(it) },
                pause = { Thread.sleep(it) },
                startMain = { startActivity(it) },
            )
        }
        // This process starts no log (it must initialise nothing), so a hand-over that did not end in a start goes to logcat by its
        // word and to the marker file. The backup alarm is still armed in every such case, and the tap's own always-on line was written before it.
        if (outcome.getOrNull() != RestartHandoff.Outcome.STARTED) {
            // The word also goes to a one-word marker file; the next main process (by the alarm) puts it in the always-on log.
            RestartHandoff.writeOutcome(this, outcome.getOrNull() ?: RestartHandoff.Outcome.START_FAILED)
            android.util.Log.w("CV:RestartActivity", "restart hand-over: ${outcome.getOrNull()?.name ?: outcome.exceptionOrNull()?.javaClass?.simpleName}")
        }
        finish()
    }
}
