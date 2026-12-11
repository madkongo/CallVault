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

    @After fun reset() { SideloadHandover.takeArrivedByHandover() }

    @Test fun `the stay dump is not read on the calling (binder) thread, only when the posted work runs`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(HandoverStay.DUMP_KEY, any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()

        SideloadHandoverWiring.onDaemonReady(app, service, offThread = { posted += it })

        verify(exactly = 0) { service.diagnosticDump(HandoverStay.DUMP_KEY, any()) }
        assertEquals("one posted step", 1, posted.size)
        posted.single().invoke()
        verify(exactly = 1) { service.diagnosticDump(HandoverStay.DUMP_KEY, any()) }
    }

    @Test fun `the arrival flag is taken at once, so it can never reach a later binder`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(any(), any()) } returns "0" }
        SideloadHandover.armingByHandover(true) {
            SideloadHandoverWiring.onDaemonReady(app, service, offThread = { /* posted work not run yet */ })
            assertFalse("taken inside the arm, not left for the posted work", SideloadHandover.takeArrivedByHandover())
        }
    }

    @Test fun `the call phase for the late-start line is read on the arming thread at arrival, only the line is posted`() {
        val service = mockk<IRecorderService>(relaxed = true) { every { diagnosticDump(any(), any()) } returns "0" }
        val posted = mutableListOf<() -> Unit>()
        var phaseReads = 0
        val told = mutableListOf<SideloadHandoverRunner.Event>()
        SideloadHandover.armingByHandover(true) {
            SideloadHandoverWiring.onDaemonReady(app, service, { posted += it }, phaseOf = { phaseReads++; CallPhase.Phase.RINGING }, logTo = { told += it })
        }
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
        assertTrue("the hand-over step comes after the re-arm thread starts", handover > rearm)
    }
}
