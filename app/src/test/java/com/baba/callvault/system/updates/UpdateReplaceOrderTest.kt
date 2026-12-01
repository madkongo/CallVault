/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W3-G17 14.7 L3 and 6.1 step 4: after an update the recorder comes back FIRST. The keep-alive start, then the spinner cancel, then the
 * recorder work; only after it do the stale-session abandon, the call read and the replace line run.
 */
class UpdateReplaceOrderTest {

    private fun ports(trace: MutableList<String>, call: UpdateCallGate.Verdict = UpdateCallGate.Verdict.UP, lines: MutableList<SafeLine> = mutableListOf()) =
        UpdatePackageReplacedReceiver.ReplacePorts(
            startKeepAlive = { trace += "keepAlive" },
            cancelSpinner = { trace += "cancelSpinner" },
            retireStale = { trace += "retire" },
            heal = { trace += "heal"; true },
            ensureRunning = { trace += "ensureRunning" },
            abandonStaleSessions = { trace += "abandonSessions" },
            readCall = { trace += "readCall"; call },
            say = { lines += it; trace += "say" },
        )

    private val plan = PostUpdateRecovery.Plan(healGrant = true, ensureRecorder = true, restartShizukuService = true, restartKeepAlive = true)

    @Test fun `the recorder work comes before the session abandon, the call read and the replace line`() {
        val trace = mutableListOf<String>()
        val p = ports(trace)
        UpdatePackageReplacedReceiver.runFirst(plan, p)
        UpdatePackageReplacedReceiver.runThen(plan, installerOurs = true, p)
        assertEquals(
            listOf("keepAlive", "cancelSpinner", "retire", "heal", "ensureRunning", "say", "abandonSessions", "readCall", "say"),
            trace,
        )
    }

    @Test fun `the replace line says who installed and whether a call was up, with no text of ours`() {
        val lines = mutableListOf<SafeLine>()
        val p = ports(mutableListOf(), UpdateCallGate.Verdict.UP, lines)
        UpdatePackageReplacedReceiver.runThen(plan, installerOurs = false, p)
        assertEquals("App replaced (installer=OUTSIDE, call=UP)", lines.last().render())
    }

    @Test fun `an unreadable gate is said as unknown`() {
        val lines = mutableListOf<SafeLine>()
        UpdatePackageReplacedReceiver.runThen(plan, true, ports(mutableListOf(), UpdateCallGate.Verdict.UNKNOWN, lines))
        assertEquals("App replaced (installer=OURS, call=UNKNOWN)", lines.last().render())
    }

    @Test fun `a plan with nothing to restart still cancels the spinner`() {
        val trace = mutableListOf<String>()
        val bare = PostUpdateRecovery.Plan(healGrant = false, ensureRecorder = false, restartShizukuService = false, restartKeepAlive = false)
        UpdatePackageReplacedReceiver.runFirst(bare, ports(trace))
        assertEquals(listOf("cancelSpinner"), trace)
    }
}
