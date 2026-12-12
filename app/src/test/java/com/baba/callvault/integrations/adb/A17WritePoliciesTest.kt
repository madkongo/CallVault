/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #407: the rules that are plain decisions. */
class A17WritePoliciesTest {

    @Test
    fun `a switch we turned on is kept when this build refuses the app's write and no second way back exists`() {
        assertEquals(
            WirelessDebuggingRelease.KEEP_CANNOT_RESTORE,
            WirelessDebuggingPolicy.releaseDecision(WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD, weEnabledIt = true, neverTurnOff = false, cannotRestore = true),
        )
    }

    @Test
    fun `the cannot-restore keep never overrides the earlier reasons`() {
        val usb = WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD
        assertEquals(WirelessDebuggingRelease.LEAVE_SETTING_ON, WirelessDebuggingPolicy.releaseDecision(usb, true, true, cannotRestore = true))
        assertEquals(WirelessDebuggingRelease.LEAVE_USERS_SWITCH, WirelessDebuggingPolicy.releaseDecision(usb, false, false, cannotRestore = true))
        assertEquals(
            WirelessDebuggingRelease.KEEP_ONLY_TRANSPORT,
            WirelessDebuggingPolicy.releaseDecision(WirelessDebuggingPlan.KEEP_ONLY_TRANSPORT, true, false, cannotRestore = true),
        )
    }

    @Test
    fun `without the block the release is what it always was`() {
        assertEquals(
            WirelessDebuggingRelease.SWITCH_OFF,
            WirelessDebuggingPolicy.releaseDecision(WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD, weEnabledIt = true, neverTurnOff = false),
        )
        assertFalse(WirelessDebuggingRelease.KEEP_CANNOT_RESTORE.leavesItOn)
    }

    @Test
    fun `only a known refusal with no other way back means nothing could restore the switch`() {
        assertTrue(WriteRestorePolicy.cannotRestoreLater(AppWriteState.BLOCKED, secondWayBack = false))
        assertFalse(WriteRestorePolicy.cannotRestoreLater(AppWriteState.BLOCKED, secondWayBack = true))
        assertFalse(WriteRestorePolicy.cannotRestoreLater(AppWriteState.WORKS, secondWayBack = false))
        assertFalse(WriteRestorePolicy.cannotRestoreLater(AppWriteState.UNKNOWN, secondWayBack = false))
    }

    // ---- the shutdown hook's decision ----

    private fun shutdown(
        mode: Boolean = true, recording: Boolean = true, recorder: Boolean = true, call: Boolean = false,
        wd: Int? = 0, gate: WirelessDebuggingEnable = WirelessDebuggingEnable.WRITE,
        appCanWrite: Boolean = false, proven: Boolean = true,
    ) = ShutdownWdPolicy.decide(mode, recording, recorder, call, wd, gate, appCanWrite, proven)

    @Test
    fun `at shutdown the switch is turned on only when every existing rule allows it`() {
        assertEquals(ShutdownWdDecision.SWITCH_ON, shutdown())
    }

    @Test
    fun `at shutdown nothing is written in Shizuku mode, with recording switched off, without a recorder or during a call`() {
        assertEquals(ShutdownWdDecision.SKIP_MODE, shutdown(mode = false))
        assertEquals(ShutdownWdDecision.SKIP_RECORDING_OFF, shutdown(recording = false))
        assertEquals(ShutdownWdDecision.SKIP_NO_RECORDER, shutdown(recorder = false))
        assertEquals(ShutdownWdDecision.SKIP_CALL, shutdown(call = true))
    }

    @Test
    fun `at shutdown nothing is done on a phone where the app can write by itself`() {
        assertEquals(ShutdownWdDecision.SKIP_APP_CAN_WRITE, shutdown(appCanWrite = true))
    }

    @Test
    fun `at shutdown an off whose cause is not proven is not the keep-alive's to undo`() {
        assertEquals(ShutdownWdDecision.SKIP_USER_STATE_UNPROVEN, shutdown(proven = false))
        // an on switch needs no proof
        assertEquals(ShutdownWdDecision.LEAVE_ALREADY_ON, shutdown(wd = 1, gate = WirelessDebuggingEnable.ALREADY_ON, proven = false))
    }

    @Test
    fun `at shutdown a switch that cannot be read is left alone`() {
        assertEquals(ShutdownWdDecision.SKIP_UNREADABLE, shutdown(wd = null))
    }

    @Test
    fun `at shutdown a switch that is on stays as it is and one the user turned off stays off`() {
        assertEquals(ShutdownWdDecision.LEAVE_ALREADY_ON, shutdown(wd = 1, gate = WirelessDebuggingEnable.ALREADY_ON))
        assertEquals(ShutdownWdDecision.LEAVE_USERS_OFF, shutdown(gate = WirelessDebuggingEnable.RESPECT_USER))
        assertEquals(ShutdownWdDecision.LEAVE_NO_WIFI, shutdown(gate = WirelessDebuggingEnable.NO_WIFI))
        assertEquals(ShutdownWdDecision.SKIP_NOT_ALLOWED, shutdown(gate = WirelessDebuggingEnable.NO_GRANT))
    }

    @Test
    fun `a record of what happened at shutdown is read back after the next boot, once`() {
        val record = ShutdownWdRecord(bootCount = 7, atMs = 1_000L, before = 0, decision = "SWITCH_ON", after = 1)
        assertEquals(null, ShutdownWdRecord.afterBootLine(record, bootCountNow = 7, wdNow = 1))
        val line = ShutdownWdRecord.afterBootLine(record, bootCountNow = 8, wdNow = 0)!!.render()
        assertTrue(line, line.contains("before=0") && line.contains("SWITCH_ON") && line.contains("after our write=1") && line.contains("now=0"))
        assertTrue(ShutdownWdRecord.afterBootLine(record, bootCountNow = 8, wdNow = null)!!.render().contains("now=unreadable"))
    }

    @Test
    fun `the line after a reboot says no write when nothing was written, and says when CallVault wrote before the report`() {
        val none = ShutdownWdRecord(bootCount = 7, atMs = 1_000L, before = 1, decision = "LEAVE_ALREADY_ON", after = null)
        val line = ShutdownWdRecord.afterBootLine(none, bootCountNow = 8, wdNow = 1)!!.render()
        assertTrue(line, line.contains("no write") && !line.contains("after our write=unreadable"))
        val refused = ShutdownWdRecord(bootCount = 7, atMs = 1_000L, before = 0, decision = ShutdownWdRecord.DECISION_NOT_WRITTEN, after = null)
        assertTrue(ShutdownWdRecord.afterBootLine(refused, bootCountNow = 8, wdNow = 0)!!.render().contains("no write"))
        val wrote = ShutdownWdRecord(bootCount = 7, atMs = 1_000L, before = 0, decision = "SWITCH_ON", after = null)
        assertTrue(ShutdownWdRecord.afterBootLine(wrote, bootCountNow = 8, wdNow = 1)!!.render().contains("after our write=unreadable"))
        val later = ShutdownWdRecord.afterBootLine(none, bootCountNow = 8, wdNow = 1, ownOnWriteAtMs = 5_000L)!!.render()
        assertTrue(later, later.contains("now=1 (CallVault tried to switch it on at") && later.contains("not known"))
    }
}
