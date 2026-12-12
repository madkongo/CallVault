/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review C11: when the `:drive` copier cannot list, the sweep starts a fresh copier and asks again, a bounded
 * number of times, and never moves the Drive work into the app's own (recording) process.
 */
class DriveCopierListingTest {

    private class FakeCopier(val n: Int) : DriveCopier {
        var closed = false
        override val where = "fake copier #$n"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long) = error("not used: tryList is injected")
        override fun close() { closed = true }
    }

    private val listing = DriveCopyProtocol.Listing(listOf("a.ogg"), emptyList(), listOf(1L))
    private val opened = ArrayList<FakeCopier>()
    private val journal = ArrayList<String>()
    private fun open(): DriveCopier = FakeCopier(opened.size + 1).also { opened += it }

    /** The `:drive` pid as the system reports it: a new process per copier unless a test says otherwise. */
    private var pidOf: () -> DriveDiagnostics.CopierProcess = {
        opened.lastOrNull()?.takeIf { !it.closed }?.let { DriveDiagnostics.CopierProcess.Running(1000 + it.n) }
            ?: DriveDiagnostics.CopierProcess.None
    }

    private var inCall = false

    private fun run(succeedOn: Int?) = runBlocking {
        DriveCopierListing.list(
            ::open, copierProcess = { pidOf() }, inCall = { inCall }, exitWaitMs = 50L, pollMs = 5L, journal = { journal += it.render() },
        ) { copier ->
            if ((copier as FakeCopier).n == succeedOn) listing to SafeLine.of(DriveLines.W_EMPTY) else null to SafeLine.of(DriveLines.LIST_OK, Arg.count(copier.n))
        }
    }

    @Test
    fun `a copier that fails to list is closed and a fresh one is asked`() {
        val out = run(succeedOn = 3)

        assertSame(listing, out.listing)
        assertEquals(3, opened.size)
        assertSame(opened[2], out.copier) // the copies of this run go through the copier that listed
        assertTrue(opened[0].closed && opened[1].closed)
        // The failure reason each fake gives is a template with its number (any one will do): "LIST ok, <n> entries".
        assertEquals(listOf("LIST ok, 1 entries", "LIST ok, 2 entries"), out.failures.map { it.render() })
    }

    @Test
    fun `a copier that never lists is given up on after a bounded number of fresh starts`() {
        val out = run(succeedOn = null)

        assertNull(out.listing)
        assertEquals(DriveCopierListing.ATTEMPTS_PER_RUN, opened.size)
        assertTrue("every copier but the returned one is let go here", opened.dropLast(1).all { it.closed })
        assertSame("the caller lets go of the last one", opened.last(), out.copier)
        assertEquals(DriveCopierListing.ATTEMPTS_PER_RUN, journal.count { it.contains("FAILED") })
    }

    @Test
    fun `a copier that lists at once is the only one started`() {
        val out = run(succeedOn = 1)

        assertNotNull(out.listing)
        assertEquals(1, opened.size)
        assertTrue(out.failures.isEmpty())
    }

    @Test
    fun `a copier process another client still holds is not restarted, and the run stops asking`() {
        pidOf = { DriveDiagnostics.CopierProcess.Running(4242) } // the same :drive process before and after letting go: the after-call copy holds it

        val out = run(succeedOn = 2)

        assertNull(out.listing)
        assertEquals("no pointless second attempt on the same wedged process", 1, opened.size)
        assertTrue(journal.joinToString("\n"), journal.any { it.contains("still running") && it.contains("4242") })
    }

    @Test
    fun `a copier process that has already gone counts as restarted`() {
        pidOf = { DriveDiagnostics.CopierProcess.None } // no :drive process left after the close

        val out = run(succeedOn = 2)

        assertNotNull(out.listing)
        assertEquals(2, opened.size)
    }

    @Test
    fun `an unreadable process list is not taken for a process that has gone`() {
        pidOf = { DriveDiagnostics.CopierProcess.Unknown(SafeLine.of(DriveLines.ARG_ONLY, Arg.cls(SecurityException::class))) }

        val out = run(succeedOn = 2)

        assertNull(out.listing)
        assertEquals(1, opened.size)
        assertEquals("kept as it is: nothing proves a restart would be real", false, opened[0].closed)
        assertTrue(journal.joinToString("\n"), journal.any { it.contains("process list unreadable") && it.contains("SecurityException") })
    }

    @Test
    fun `a process list that becomes unreadable during the wait stops the restart too`() {
        var reads = 0
        pidOf = {
            if (reads++ == 0) DriveDiagnostics.CopierProcess.Running(1001) else DriveDiagnostics.CopierProcess.Unknown(SafeLine.of(DriveLines.PROCESS_LIST_NONE))
        }

        val out = run(succeedOn = 2)

        assertNull(out.listing)
        assertEquals(1, opened.size)
        assertTrue(journal.joinToString("\n"), journal.any { it.contains("process list unreadable") && it.contains("no process list") })
    }

    @Test
    fun `no copier is restarted while a call is in progress`() {
        inCall = true

        val out = run(succeedOn = 2)

        assertNull(out.listing)
        assertEquals("the first listing runs, the restarts wait for the call to end", 1, opened.size)
        assertEquals("the copier is left as it is during the call, not closed (which ends :drive)", false, opened[0].closed)
        assertTrue(journal.joinToString("\n"), journal.any { it.contains("DEFERRED") && it.contains("call") })
    }

    @Test
    fun `there is no in-app copier any more`() {
        val gone = runCatching { Class.forName("com.baba.callvault.system.storage.LocalDriveCopier") }
        assertTrue("LocalDriveCopier must not exist: Drive work never runs in the recording process", gone.isFailure)
    }
}
