/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (#393, slice g): the always-on lines are typed, hold no name or number, and the level gate sends nothing to an old recorder. */
class CallSwitchLogTest {

    @Test fun `the level gate sends nothing to a recorder below level 4, an unreadable level, or a build with the feature off (L4)`() {
        assertEquals(LevelGateReason.RECORDER_OLD, CallSwitchLevelGate.refusal(3, buildOn = true))
        assertEquals(LevelGateReason.RECORDER_OLD, CallSwitchLevelGate.refusal(0, buildOn = true))
        assertEquals(LevelGateReason.LEVEL_UNREADABLE, CallSwitchLevelGate.refusal(null, buildOn = true))
        assertEquals(LevelGateReason.DISABLED_BUILD, CallSwitchLevelGate.refusal(4, buildOn = false))
        assertNull(CallSwitchLevelGate.refusal(4, buildOn = true))
        assertNull(CallSwitchLevelGate.refusal(7, buildOn = true))
    }

    @Test fun `a failed route line carries the typed reason, the blocking guard, the lost time and the switch count`() {
        val line = CallSwitchLog.failed(RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.PROBE_SILENT), 20_000, 2).render()
        assertTrue(line, line.contains("LOST_SIDE_NO_ROUTE") && line.contains("PROBE_SILENT") && line.contains("20000") && line.contains("switches=2"))
    }

    @Test fun `the composite offset line names both sources and the offset`() {
        val line = CallSwitchLog.compositeOffset(SideSource.VC_CH0, SideSource.SINK, 12, 998.4, 3000, 2990).render()
        assertTrue(line, line.contains("VC_CH0") && line.contains("SINK") && line.contains("offset=12ms"))
    }

    @Test fun `the mic clearance line shows which shipped term failed as a bit mask`() {
        val failed = ShippedMicClearance { false }.evaluate(ShippedInputs(true, 100, true, true, true, false, true, true, true))
        val line = CallSwitchLog.micClearance(failed).render()
        // term 7 is "samsung": bit 7 = 128
        assertTrue(line, line.contains("cleared=false") && line.contains("failed=128"))
    }

    @Test fun `the sink closed line says why, how many slots were zeroed and held`() {
        val line = CallSwitchLog.sinkClosed(SinkPrivacyGuard.CloseReason.FOREIGN_PLAYER, 12, 0).render()
        assertTrue(line, line.contains("FOREIGN_PLAYER") && line.contains("zeroed=12"))
    }

    @Test fun `a near test line never holds more than a code and numbers`() {
        val line = CallSwitchLog.nearTest(NearResult.LiveIsFar(0.91, 180)).render()
        assertTrue(line, line.contains("LIVE_IS_FAR") && line.contains("r100=91") && line.contains("lag=180ms"))
        assertFalse(CallSwitchLog.nearTest(NearResult.Unknown("SPEAKER")).render().contains("Exception"))
    }

    @Test fun `the verdict and span lines render for every verdict`() {
        listOf(SegmentVerdict.Ok, SegmentVerdict.Failed(1, SegmentVerdict.Side.FAR, 30_000), SegmentVerdict.Unknown(2)).forEach { assertTrue(CallSwitchLog.verdict(it).render().isNotEmpty()) }
        val span = SourceSpan(0, 5_000, SideSource.VC_CH0, SideSource.SINK, NearBasis.MAP)
        assertTrue(CallSwitchLog.sourceSpan(span).render().contains("ms=5000"))
    }
}
