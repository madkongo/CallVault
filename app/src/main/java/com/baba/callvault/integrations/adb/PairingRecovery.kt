/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import kotlinx.coroutines.CancellationException

/**
 * What the pairing refresh does when its own relaunch of the recorder failed (BabApps #496, coordinator round 1b): ONE ask for the keep-alive
 * service's own recovery, where the mode allows a relaunch at all (a call is up, or its arm window is open). Between calls this mode's rule is that
 * "recorder down" is normal and nothing relaunches it (a death after our release must not switch Wireless debugging back on), so a stronger action would
 * break the rule: it stands down and says so.
 */
internal object PairingRecovery {
    enum class Action { ASKED, STOOD_DOWN }

    fun run(verdict: DuringCallsWdPolicy.Relaunch, startKeepAlive: () -> Unit, say: (SafeLine) -> Unit): Action {
        if (verdict != DuringCallsWdPolicy.Relaunch.PROCEED) {
            say(SafeLine.of(WdLines.PR_RECOVERY_STAND_DOWN, Arg.code(verdict)))
            return Action.STOOD_DOWN
        }
        return try {
            startKeepAlive()
            say(SafeLine.of(WdLines.PR_RECOVERY_ASKED))
            Action.ASKED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            say(SafeLine.of(WdLines.PR_FAILED_THREW, Arg.cls(e)))
            Action.STOOD_DOWN
        }
    }
}
