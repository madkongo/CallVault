/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-D (N2-011): the one answer to "may adbd be restarted now?", its truth table, and where it is asked. */
class CallBlockReasonTest {

    private fun src(rel: String): String =
        listOf("src/main/java/com/baba/callvault/$rel", "app/src/main/java/com/baba/callvault/$rel").map(::File).first { it.exists() }.readText()

    private fun masked(source: String) = com.baba.callvault.guards.GuardKit.clean(source).masked

    /** The block that follows [marker], braces counted on comment- and string-blanked text. */
    private fun bodyOf(source: String, marker: String): String {
        val m = masked(source)
        val at = m.indexOf(marker)
        require(at >= 0) { "marker not found: $marker" }
        val open = m.indexOf('{', at)
        var depth = 0
        for (i in open until m.length) {
            when (m[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return m.substring(open, i + 1)
            }
        }
        error("unbalanced braces after $marker")
    }

    @Test
    fun `nothing up and every read answered is no block`() {
        assertNull(CallBlockReason.decide(recordingLive = false, callUp = false, localFallback = false))
    }

    @Test
    fun `a live recording is named first, then a call, then the fallback`() {
        assertEquals(CallBlock.RECORDING_LIVE, CallBlockReason.decide(true, true, true))
        assertEquals(CallBlock.CALL_UP, CallBlockReason.decide(false, true, true))
        assertEquals(CallBlock.LOCAL_FALLBACK, CallBlockReason.decide(false, false, true))
    }

    @Test
    fun `a read that failed is never no call, whichever one it is`() {
        assertEquals(CallBlock.UNREADABLE, CallBlockReason.decide(null, false, false))
        assertEquals(CallBlock.UNREADABLE, CallBlockReason.decide(false, null, false))
        assertEquals(CallBlock.UNREADABLE, CallBlockReason.decide(false, false, null))
    }

    @Test
    fun `a proven call still wins over a failed read`() {
        assertEquals(CallBlock.CALL_UP, CallBlockReason.decide(null, true, false))
    }

    @Test
    fun `a refused arm says a call, not a recording, unless a recording is live`() {
        assertEquals(LoopbackArm.BUSY_RECORDING, CallBlock.RECORDING_LIVE.toBusyArm())
        assertEquals(LoopbackArm.BUSY_CALL, CallBlock.CALL_UP.toBusyArm())
        assertEquals(LoopbackArm.BUSY_CALL, CallBlock.UNREADABLE.toBusyArm())
    }

    @Test
    fun `arming asks the veto inside the lock after every wait and before the adbd restart`() {
        val shell = src("integrations/adb/AdbShell.kt")
        val arm = bodyOf(shell, "private fun armLoopbackLocked(")
        val veto = arm.indexOf("armBehindVeto(context, mayProceed)")
        val restart = arm.indexOf("markOwnAdbdRestart()")
        val connect = arm.indexOf("ensureConnected(")
        assertTrue("the veto must exist in the arm: $veto", veto > 0)
        assertTrue("the veto must come before the restart: $veto $restart", veto < restart)
        assertTrue("the veto must come after the connection wait: $veto $connect", veto > connect)
    }

    @Test
    fun `the in-lock look is the binder-free one on every in-lock path`() {
        val offline = src("integrations/adb/OfflineRecording.kt")
        assertTrue(offline.contains("mayProceed = { CallBlockReason.nowInLock(context) }"))
        assertTrue(offline.contains("val veto = { CallBlockReason.nowInLock(context)"))
        assertTrue(offline.contains("modeBlock(context, store) ?: CallBlockReason.nowInLock(context)"))
        assertTrue("the binder read stays out of the in-lock decision", !bodyOf(src("integrations/adb/CallBlockReason.kt"), "fun nowInLock(").contains("askHost = true"))
    }

    @Test
    fun `the Settings toggle passes the veto on both the arm and the close, and the launcher does not`() {
        val offline = src("integrations/adb/OfflineRecording.kt")
        assertTrue(bodyOf(offline, "private fun enableLocked(").contains("armLoopbackIfNeededWithReason(context, mayProceed"))
        assertTrue(bodyOf(offline, "private fun disableLocked(").contains("disarmLoopback(context, veto)"))
        // The launcher's re-arm (a call that needs the recorder) takes the default: never refused.
        val launcher = src("server/RecorderServerLauncher.kt")
        assertTrue(!launcher.contains("mayProceed"))
    }

    @Test
    fun `a refusal inside the lock on the close becomes the pending close`() {
        val disable = bodyOf(src("integrations/adb/OfflineRecording.kt"), "private fun disableLocked(")
        assertTrue(disable.contains("vetoedInLock"))
        assertTrue(disable.contains("PendingDisarmStore(context).set()"))
    }
}
