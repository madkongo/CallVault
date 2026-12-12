/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §2.1, §16.4 (N2-027): the lock-screen rule and the API 30 fence as pure decisions. */
class LockedActionFenceTest {

    private val stop = RecordingForegroundService.ACTION_STOP_RECORDING

    @Test
    fun `the six buttons need the unlock, mark and record do not`() {
        val six = listOf(
            RecordingForegroundService.ACTION_STOP_RECORDING, RecordingForegroundService.ACTION_PAUSE_RECORDING,
            RecordingForegroundService.ACTION_RESUME_RECORDING, DaemonKeepAliveService.ACTION_VOIP_STOP,
            DaemonKeepAliveService.ACTION_VOIP_PAUSE, DaemonKeepAliveService.ACTION_VOIP_RESUME,
        )
        six.forEach { assertTrue(it, LockScreenActions.requiresUnlock(it)) }
        listOf(
            RecordingForegroundService.ACTION_MANUAL_START, RecordingForegroundService.ACTION_FLAG_MOMENT,
            RecordingForegroundService.ACTION_START_RECORDING, DaemonKeepAliveService.ACTION_VOIP_FLAG_MOMENT,
            DaemonKeepAliveService.ACTION_VOIP_RECORD_NOW, "com.example.other", "",
        ).forEach { assertFalse(it, LockScreenActions.requiresUnlock(it)) }
        assertFalse(LockScreenActions.requiresUnlock(null))
    }

    @Test
    fun `each button maps to one kind and to its own service, and an unknown action maps to none`() {
        assertEquals(LockKind.STOP, LockScreenActions.kindOf(DaemonKeepAliveService.ACTION_VOIP_STOP))
        assertEquals(LockKind.PAUSE, LockScreenActions.kindOf(RecordingForegroundService.ACTION_PAUSE_RECORDING))
        assertEquals(LockKind.RESUME, LockScreenActions.kindOf(DaemonKeepAliveService.ACTION_VOIP_RESUME))
        assertEquals(RecordingForegroundService::class.java, LockScreenActions.serviceOf(stop))
        assertEquals(DaemonKeepAliveService::class.java, LockScreenActions.serviceOf(DaemonKeepAliveService.ACTION_VOIP_PAUSE))
        assertNull(LockScreenActions.serviceOf("android.intent.action.DELETE"))
        assertNull(LockScreenActions.kindOf(null))
    }

    @Test
    fun `only below API 31 does a button go through the unlock step`() {
        assertTrue(LockScreenActions.needsTrampoline(30))
        assertFalse(LockScreenActions.needsTrampoline(31))
        assertFalse(LockScreenActions.needsTrampoline(35))
    }

    private fun judge(sdk: Int, action: String?, from: Boolean, via: Boolean, reading: LockReading, reads: IntArray = intArrayOf(0)) =
        LockedActionFence.judge(sdk, action, from, via) { reads[0]++; reading }

    @Test
    fun `from API 31 the fence never judges and never reads the lock`() {
        val reads = intArrayOf(0)
        assertEquals(LockedActionFence.Verdict.APPLY, judge(31, stop, true, false, LockReading.LOCKED, reads))
        assertEquals(0, reads[0])
    }

    @Test
    fun `on API 30 a command that is not a notification button is never held, and never reads the lock`() {
        val reads = intArrayOf(0)
        // The hang-up stop carries no extra; a mark is not one of the six.
        assertEquals(LockedActionFence.Verdict.APPLY, judge(30, stop, false, false, LockReading.LOCKED, reads))
        assertEquals(LockedActionFence.Verdict.APPLY, judge(30, RecordingForegroundService.ACTION_FLAG_MOMENT, true, false, LockReading.LOCKED, reads))
        assertEquals(0, reads[0])
    }

    @Test
    fun `what the unlock step sent is never held, whatever the lock reads`() {
        val reads = intArrayOf(0)
        assertEquals(LockedActionFence.Verdict.APPLY, judge(30, stop, false, true, LockReading.LOCKED, reads))
        assertEquals(LockedActionFence.Verdict.APPLY, judge(30, stop, true, true, LockReading.UNKNOWN, reads))
        assertEquals(0, reads[0])
    }

    @Test
    fun `a notification tap on API 30 applies only on a positive unlocked read, else waits once`() {
        assertEquals(LockedActionFence.Verdict.APPLY, judge(30, stop, true, false, LockReading.UNLOCKED))
        assertEquals(LockedActionFence.Verdict.SETTLE, judge(30, stop, true, false, LockReading.LOCKED))
        assertEquals(LockedActionFence.Verdict.SETTLE, judge(30, stop, true, false, LockReading.UNKNOWN))
    }

    @Test
    fun `after the settle only an unlocked read applies, a locked or unreadable one refuses`() {
        assertTrue(LockedActionFence.afterSettle(LockReading.UNLOCKED))
        assertFalse(LockedActionFence.afterSettle(LockReading.LOCKED))
        assertFalse(LockedActionFence.afterSettle(LockReading.UNKNOWN))
    }
}
