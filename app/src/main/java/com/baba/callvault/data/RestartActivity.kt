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
 * No UI. Runs in the `:restart` process (see [RestartHandoff]): starts MainActivity, ends the old process, finishes. A plain
 * [Activity], so it loads no AppCompat, no database, no preferences and no Room; CallVaultApplication returns before its start-up.
 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RestartHandoff.run(
            intent, Process.myPid(), Process.myUid(), packageName,
            running = { RestartHandoff.runningProcs(this) },
            startMain = { startActivity(it) },
            cancelBackup = { RestoreRestart.cancelRelaunch(this) },
            end = { RestartHandoff.endProcess(it) },
        )
        finish()
    }
}
