/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import com.baba.callvault.server.callwatch.CallWatchSessions
import com.baba.callvault.services.recording.OrphanRecorderSession
import com.baba.callvault.services.recording.OrphanSessionPolicy
import com.baba.callvault.services.recording.OrphanSessionPolicy.Action
import com.baba.callvault.services.recording.OrphanSessionPolicy.StartVerdict
import com.baba.callvault.services.recording.SettleTrigger
import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * Design 2026-12-10 §5.7 step 1 (r4 L2) and §5.4 "App side" / §5.18 R4-H1, one row per [SettleTrigger] value: a new value fails
 * [everyTriggerHasARow] until it is mapped here. The design says "13"; the enum has 12 values on 2026-12-10, every one listed in §5.7.
 */
@RunWith(Parameterized::class)
class WatchOwnedSettleTest(private val trigger: SettleTrigger) {

    private class Rec(var watch: CallWatchSessions.Session?) : OrphanRecorderSession.Recorder {
        var legacyStops = 0
        val idStops = mutableListOf<String>()
        var recording = true
        var stopByIdWorks = true
        override fun isRecording(): Boolean = recording
        override fun stopRecording() { legacyStops++ }
        override fun watchSession(): CallWatchSessions.Session? = watch
        override fun stopWatchSession(id: String): Boolean {
            idStops += id
            if (stopByIdWorks) { recording = false; watch = null }
            return stopByIdWorks
        }
    }

    private class Env : OrphanRecorderSession.Environment {
        val lines = mutableListOf<String>()
        override fun ownedHere() = false
        override fun callInProgress(): Boolean? = false
        override fun orphanStartedAt(exclude: File?): Long? = 1L
        override fun lastNoCallAt() = 2L
        override fun liveCallBeganAt(): Long? = null
        override fun markNoCall() = Unit
        override fun markNoSession() = Unit
        override fun scheduleRescue() = Unit
        override fun record(line: SafeLine) { lines += line.render() }
    }

    private val isStart = trigger.name.startsWith("CALL_START_") || trigger == SettleTrigger.APP_CALL_START

    @Test
    fun `a RECORDING watch session is WATCH_OWNED and never stopped`() {
        val rec = Rec(CallWatchSessions.Session("w1", CallWatchSessions.State.RECORDING))
        val out = OrphanRecorderSession.resolve(rec, Env(), trigger)
        assertEquals(Action.WATCH_OWNED, out.action)
        assertEquals(0, rec.legacyStops)
        assertTrue(rec.idStops.isEmpty())
        val verdict = OrphanSessionPolicy.forStart(out.action, out.stillRecording, trigger = trigger)
        when {
            trigger == SettleTrigger.APP_CALL_START -> assertEquals(StartVerdict.FAIL_BUSY, verdict)
            trigger.name.startsWith("CALL_START_") -> assertEquals(StartVerdict.WATCH_HAS_IT, verdict)
        }
    }

    @Test
    fun `an ENDING watch session is stopped by its id on a start trigger (like STOP_ORPHAN), left alone otherwise`() {
        val rec = Rec(CallWatchSessions.Session("w2", CallWatchSessions.State.ENDING))
        val out = OrphanRecorderSession.resolve(rec, Env(), trigger)
        assertEquals(0, rec.legacyStops)
        if (isStart) {
            assertEquals(listOf("w2"), rec.idStops)
            assertEquals(StartVerdict.START, OrphanSessionPolicy.forStart(out.action, out.stillRecording, trigger = trigger))
        } else {
            assertEquals(Action.WATCH_OWNED, out.action)
            assertTrue(rec.idStops.isEmpty())
        }
    }

    @Test
    fun `an ENDING session whose stop is not confirmed is FAIL_BUSY on a start trigger`() {
        if (!isStart) return
        val rec = Rec(CallWatchSessions.Session("w3", CallWatchSessions.State.ENDING)).apply { stopByIdWorks = false }
        val out = OrphanRecorderSession.resolve(rec, Env(), trigger)
        assertEquals(StartVerdict.FAIL_BUSY, OrphanSessionPolicy.forStart(out.action, out.stillRecording, trigger = trigger))
    }

    @Test
    fun `no live watch session (switch off, older recorder, only ENDED ones) takes today's path`() {
        val rec = Rec(null)
        val out = OrphanRecorderSession.resolve(rec, Env(), trigger)
        assertTrue(out.action != Action.WATCH_OWNED)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun triggers(): List<Array<Any>> = SettleTrigger.entries.map { arrayOf<Any>(it) }

        /** Every value the design names (§5.7 step 1); a new one must be mapped here first. */
        private val MAPPED = setOf(
            "APP_START", "PHONE_CALL_ENDED", "CALL_END_CHECK", "RESCUE_CHECK", "APP_CALL_START", "APP_CALL_ENDED",
            "CALL_START_APP_CALL_MIX", "CALL_START_DAEMON", "CALL_START_HANDOFF",
            "CALL_START_APP_CALL_MIX_AFTER_WAITING", "CALL_START_DAEMON_AFTER_WAITING", "CALL_START_HANDOFF_AFTER_WAITING",
        )
    }

    @Test
    fun everyTriggerHasARow() {
        assertEquals(MAPPED, SettleTrigger.entries.map { it.name }.toSet())
    }
}
