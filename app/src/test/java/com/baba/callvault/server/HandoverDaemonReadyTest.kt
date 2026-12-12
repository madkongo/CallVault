/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-D2 r2 Kotlin M2 / general L6: `onDaemonReady` runs on a binder thread INSIDE the swap's write lock. Its bounded reads (the stay dump, up
 * to 500 ms) and the phase read move off that thread, and the step comes after the VoIP re-arm has started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoverDaemonReadyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After fun reset() { assertFalse("no arrival leaves its flag set", SideloadHandover.isArrivingByHandover()) }

    @Test fun `the stay dump is not read on the calling (binder) thread, only when the posted work runs`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(HandoverStay.DUMP_KEY, any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()

        SideloadHandoverWiring.onDaemonReady(app, service, offThread = { posted += it }, arrivedByHandover = false)

        verify(exactly = 0) { service.diagnosticDump(HandoverStay.DUMP_KEY, any()) }
        assertEquals("one posted step", 1, posted.size)
        posted.single().invoke()
        verify(exactly = 1) { service.diagnosticDump(HandoverStay.DUMP_KEY, any()) }
    }

    @Test fun `the arrival flag is read into the delivery's record, so it can never reach a later binder`() {
        val seen = mutableListOf<Boolean>()
        val saved = RecorderConnection.onDaemonReady
        RecorderConnection.onDaemonReady = { seen += it.byHandover }
        try {
            fun recorder() = mockk<IRecorderService>(relaxed = true).also { every { it.asBinder() } returns mockk(relaxed = true) }
            SideloadHandover.armingByHandover(true) { RecorderConnection.onBinderReceived(recorder()) }
            RecorderConnection.onBinderReceived(recorder())
            assertEquals("the hand-over delivery carries the flag, the next one does not", listOf(true, false), seen)
        } finally {
            RecorderConnection.forceClear(TestDropReason.R)
            RecorderConnection.onDaemonReady = saved
        }
    }

    @Test fun `the hand-over flag and arrival time given by the record are used, not the flag of the moment`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(any(), any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()
        val told = mutableListOf<SideloadHandoverRunner.Event>()
        // No arrival is being armed now, but the record says this recorder came by hand-over.
        SideloadHandoverWiring.onDaemonReady(app, service, { posted += it }, phaseOf = { CallPhase.Phase.RINGING }, logTo = { told += it }, arrivedByHandover = true)
        posted.single().invoke()
        assertEquals(listOf<SideloadHandoverRunner.Event>(SideloadHandoverRunner.Event.LateStart(0L)), told)
    }

    // L1: a replay reads the phase NOW; a call that began after the recorder arrived is not a late start.
    private fun replay(phase: CallPhase.Phase, answeredAgeMs: Long?, ringedAtOrBefore: Boolean): List<SideloadHandoverRunner.Event> {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(any(), any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()
        val told = mutableListOf<SideloadHandoverRunner.Event>()
        SideloadHandoverWiring.onDaemonReady(
            app, service, { posted += it }, phaseOf = { phase }, logTo = { told += it },
            arrivedByHandover = true, arrivedAt = 1_000L, replayed = true, ringedAtOrBefore = { ringedAtOrBefore },
        )
        posted.single().invoke()
        return told
    }

    @Test fun `a replay tells a ring that began at or before the arrival, and not one that began after it`() {
        assertEquals(listOf<SideloadHandoverRunner.Event>(SideloadHandoverRunner.Event.LateStart(0L)), replay(CallPhase.Phase.RINGING, null, ringedAtOrBefore = true))
        assertTrue(replay(CallPhase.Phase.RINGING, null, ringedAtOrBefore = false).isEmpty())
    }

    @Test fun `a replay tells an answer with a known time, and nothing for an answer of unknown or later time or a carrier call`() {
        fun told(phase: CallPhase.Phase, age: Long?, byHandover: Boolean = true): List<SideloadHandoverRunner.Event> {
            val out = mutableListOf<SideloadHandoverRunner.Event>()
            SideloadHandoverWiring.reportLateStartOfReplay(byHandover, { phase }, { age }, { false }) { out += it }
            return out
        }
        assertEquals(listOf<SideloadHandoverRunner.Event>(SideloadHandoverRunner.Event.LateStart(7_000L)), told(CallPhase.Phase.ANSWERED, 7_000L))
        assertTrue("answered later than the arrival, or unknown (a carrier call keeps no time)", told(CallPhase.Phase.ANSWERED, null).isEmpty())
        assertTrue(told(CallPhase.Phase.NONE, null).isEmpty())
        assertTrue("an unreadable phase is unknown", SideloadHandoverWiring.reportLateStartOfReplay(true, { error("unreadable") }, { 1L }, { true }) { error("told") } == Unit)
        assertTrue("not by hand-over: nothing", told(CallPhase.Phase.ANSWERED, 7_000L, byHandover = false).isEmpty())
    }

    @Test fun `a live delivery keeps telling a ring and an answer of unknown time as before`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(any(), any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()
        val told = mutableListOf<SideloadHandoverRunner.Event>()
        SideloadHandoverWiring.onDaemonReady(app, service, { posted += it }, phaseOf = { CallPhase.Phase.ANSWERED }, logTo = { told += it }, arrivedByHandover = true, arrivedAt = 1_000L)
        posted.single().invoke()
        assertEquals(listOf<SideloadHandoverRunner.Event>(SideloadHandoverRunner.Event.LateStart(null)), told)
    }

    @Test fun `the call phase for the late-start line is read on the arming thread at arrival, only the line is posted`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(any(), any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()
        var phaseReads = 0
        val told = mutableListOf<SideloadHandoverRunner.Event>()
        SideloadHandover.armingByHandover(true) {
            SideloadHandoverWiring.onDaemonReady(app, service, { posted += it }, phaseOf = { phaseReads++; CallPhase.Phase.RINGING }, logTo = { told += it }, arrivedByHandover = SideloadHandover.isArrivingByHandover())
        }
        // (the flag of the moment is the default: a caller that has a delivery's record passes it explicitly, see the test above)
        assertEquals("read at the arrival, before the posted work runs", 1, phaseReads)
        assertTrue(told.isEmpty())
        posted.single().invoke()
        assertEquals("the posted work does not read the phase again", 1, phaseReads)
        assertEquals(listOf<SideloadHandoverRunner.Event>(SideloadHandoverRunner.Event.LateStart(0L)), told)
    }

    @Test fun `the application starts the VoIP re-arm before it posts the hand-over step`() {
        val text = listOf("app/src/main/java/com/baba/callvault/CallVaultApplication.kt", "src/main/java/com/baba/callvault/CallVaultApplication.kt")
            .map { File(it) }.first { it.exists() }.readText()
        val start = text.indexOf("internal fun onDaemonReady(")
        assertTrue(start >= 0)
        val body = text.substring(start)
        val rearm = body.indexOf("cv-voip-rearm")
        val handover = body.indexOf("SideloadHandoverWiring.onDaemonReady(")
        assertTrue("both present", rearm >= 0 && handover >= 0)
        assertTrue("the step is given the delivery's own flag and arrival time", body.contains("arrivedByHandover = rec.byHandover, arrivedAt = rec.arrivedAt"))
        assertTrue("the hand-over step comes after the re-arm thread starts", handover > rearm)
        assertTrue("the VoIP re-arm is the first real step, before the bounded host reads", rearm < body.indexOf("BoundedCall.run"))
    }
}
