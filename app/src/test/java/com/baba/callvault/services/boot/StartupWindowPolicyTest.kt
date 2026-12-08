/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.services.boot.StartupWindowPolicy.CauseClass
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.boot.StartupWindowPolicy.EndNotice
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.RecorderDownAlertPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #538 (design 2026-12-08 section 6.1): the pure rules of the per-boot start-up window. */
class StartupWindowPolicyTest {
    private val proven = setOf(
        ReadinessNotice.MIC_OFF, ReadinessNotice.PHONE_PERMISSION_OFF, ReadinessNotice.AUTO_BLOCKER,
        ReadinessNotice.NO_DEBUGGING, ReadinessNotice.WD_OFF_BY_USER, ReadinessNotice.SHIZUKU_NO_PERMISSION,
    )
    private val startup = setOf(
        ReadinessNotice.STARTING, ReadinessNotice.STUCK, ReadinessNotice.NEEDS_WIFI, ReadinessNotice.NEEDS_WIFI_TO_RESTART,
        ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED, ReadinessNotice.WIFI_UP_ALLOW_PROMPT, ReadinessNotice.SHIZUKU_NOT_RUNNING,
        ReadinessNotice.SHIZUKU_NO_BIND, ReadinessNotice.SHIZUKU_KILLED, ReadinessNotice.PAIRING_LOST,
    )

    @Test fun `holds a start-up cause inside the grace`() {
        assertNull(StartupWindowPolicy.dueClose(StartupWindowPolicy.STARTUP_GRACE_MS - 1, failedRuns = 5))
        assertNull(StartupWindowPolicy.dueClose(0L, failedRuns = 0))
    }

    @Test fun `does not close on time alone with fewer than MIN_FAILED_RUNS failed runs`() {
        assertNull(StartupWindowPolicy.dueClose(StartupWindowPolicy.STARTUP_GRACE_MS, StartupWindowPolicy.MIN_FAILED_RUNS - 1))
        assertNull(StartupWindowPolicy.dueClose(StartupWindowPolicy.HARD_CAP_MS - 1, 0))
    }

    @Test fun `closes TIMED_OUT at STARTUP_GRACE_MS once two runs failed`() {
        assertEquals(Close.TIMED_OUT, StartupWindowPolicy.dueClose(StartupWindowPolicy.STARTUP_GRACE_MS, StartupWindowPolicy.MIN_FAILED_RUNS))
    }

    @Test fun `closes HARD_CAP at RecorderDownAlertPolicy GRACE_MS with no runs at all`() {
        assertEquals(RecorderDownAlertPolicy.GRACE_MS, StartupWindowPolicy.HARD_CAP_MS)
        assertEquals(Close.HARD_CAP, StartupWindowPolicy.dueClose(RecorderDownAlertPolicy.GRACE_MS, failedRuns = 0))
        assertEquals("the hard cap outranks the timed-out close", Close.HARD_CAP, StartupWindowPolicy.dueClose(RecorderDownAlertPolicy.GRACE_MS, failedRuns = 9))
    }

    @Test fun `every ReadinessNotice has a class, and the three lists cover all of them with no overlap`() {
        val notDown = ReadinessNotice.entries.filter { StartupWindowPolicy.classify(it) == CauseClass.NOT_DOWN }.toSet()
        assertEquals(startup, ReadinessNotice.entries.filter { StartupWindowPolicy.classify(it) == CauseClass.STARTUP }.toSet())
        assertEquals(proven, ReadinessNotice.entries.filter { StartupWindowPolicy.classify(it) == CauseClass.PROVEN }.toSet())
        assertEquals("a new value must be classified on purpose", ReadinessNotice.entries.toSet(), startup + proven + notDown)
        assertTrue(ReadinessNotice.READY in notDown && ReadinessNotice.ARMED_FOR_CALLS in notDown)
    }

    @Test fun `never holds a proven cause and holds every start-up cause`() {
        proven.forEach { assertEquals(it.name, CauseClass.PROVEN, StartupWindowPolicy.classify(it)) }
        startup.forEach { assertEquals(it.name, CauseClass.STARTUP, StartupWindowPolicy.classify(it)) }
    }

    @Test fun `an unreadable cause is held, an unknown is never proof`() {
        assertEquals(CauseClass.STARTUP, StartupWindowPolicy.classify(null))
    }

    @Test fun `every close that tells names a notice and the two that do not are READY and SWITCHED_OFF`() {
        assertEquals(setOf(Close.READY, Close.SWITCHED_OFF), Close.entries.filterNot { it.tells }.toSet())
        assertTrue(Close.CALL_BRINGUP_FAILED.tells && Close.PROVEN_CAUSE.tells && Close.HARD_CAP.tells && Close.TIMED_OUT.tells)
    }

    @Test fun `the end notice is 4719 for PAIRING_LOST, 4739 for proven WD off, 4716 otherwise, never two`() {
        assertEquals(EndNotice.PAIRING_LOST_4719, StartupWindowPolicy.endNotice(ReadinessNotice.PAIRING_LOST, wdCheckHeld = true, wdProvenOff = true))
        assertEquals(EndNotice.WD_SWITCH_ON_4739, StartupWindowPolicy.endNotice(ReadinessNotice.STARTING, wdCheckHeld = true, wdProvenOff = true))
        assertEquals("an unreadable WD state is never proof, so it never says 'turn on'", EndNotice.WD_CHECK_4739, StartupWindowPolicy.endNotice(ReadinessNotice.STARTING, wdCheckHeld = true, wdProvenOff = false, wdUnreadable = true))
        assertEquals("a named cause keeps its own words", EndNotice.RECORDER_DOWN_4716, StartupWindowPolicy.endNotice(ReadinessNotice.NEEDS_WIFI, wdCheckHeld = true, wdProvenOff = false, wdUnreadable = true))
        assertEquals("a readable state that is on holds nothing to say", EndNotice.RECORDER_DOWN_4716, StartupWindowPolicy.endNotice(ReadinessNotice.STARTING, wdCheckHeld = true, wdProvenOff = false))
        assertEquals("no 4739 was held", EndNotice.RECORDER_DOWN_4716, StartupWindowPolicy.endNotice(ReadinessNotice.NEEDS_WIFI, wdCheckHeld = false, wdProvenOff = true))
        assertEquals(EndNotice.RECORDER_DOWN_4716, StartupWindowPolicy.endNotice(null, wdCheckHeld = false, wdProvenOff = false))
    }

    @Test fun `a window is never reopened in the same boot, and an uptime that went back is a new boot`() {
        assertTrue(StartupWindowPolicy.isSameBoot(7, 1_000L, 5_000L, 7, 999_999L, 90_000L))
        assertFalse(StartupWindowPolicy.isSameBoot(7, 1_000L, 5_000L, 8, 1_000L, 90_000L))
        assertFalse("elapsed before the opening is another boot", StartupWindowPolicy.isSameBoot(7, 1_000L, 50_000L, 7, 1_000L, 10_000L))
    }

    @Test fun `boot identity falls back to the wall clock when BOOT_COUNT is missing`() {
        val tolerance = BootUnlockGap.CLOCK_TOLERANCE_MS
        assertTrue(StartupWindowPolicy.isSameBoot(-1, 1_700_000_000_000L, 5_000L, -1, 1_700_000_000_000L + tolerance, 90_000L))
        assertFalse(StartupWindowPolicy.isSameBoot(-1, 1_700_000_000_000L, 5_000L, -1, 1_700_000_000_000L + tolerance + 1, 90_000L))
        assertFalse("a count that was readable then and not now is not the same boot", StartupWindowPolicy.isSameBoot(7, 1_000L, 5_000L, -1, 1_000L, 90_000L))
    }

    @Test fun `the constants hold the design's calculated numbers`() {
        assertEquals(120_000L, StartupWindowPolicy.STARTUP_GRACE_MS)
        assertEquals(2, StartupWindowPolicy.MIN_FAILED_RUNS)
        assertEquals(180_000L, StartupWindowPolicy.HARD_CAP_MS)
    }
}
