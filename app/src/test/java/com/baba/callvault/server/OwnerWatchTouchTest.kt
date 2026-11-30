/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G05 §4.1 (#397): the Shizuku host reaches the app's provider only when the package is POSITIVELY not stopped (a touch starts a
 * stopped package's process), at most [OwnerWatchTouch.MAX_TOUCHES_PER_DEATH] times per app death and never twice at once, so a
 * failing touch cannot become one binder call per client transaction.
 */
class OwnerWatchTouchTest {

    private val posted = ArrayList<() -> Unit>()
    private val said = ArrayList<String>()
    private var stopped: Boolean? = false
    private var touches = 0
    private var touchResult = true
    private var touchThrows = false

    private fun gate() = OwnerWatchTouch(
        isAppStopped = { stopped },
        touch = { touches++; if (touchThrows) error("boom"); touchResult },
        post = { posted += it },
        say = { said += it },
    )

    private fun runPosted() { val jobs = posted.toList(); posted.clear(); jobs.forEach { it() } }

    @Test
    fun `a request touches the provider when the app is positively not stopped`() {
        val g = gate()
        assertTrue(g.request())
        runPosted()
        assertEquals(1, touches)
    }

    @Test
    fun `a stopped app is never touched, and it is said`() {
        stopped = true
        val g = gate()
        g.request(); runPosted()
        assertEquals(0, touches)
        assertTrue(said.single().contains("stopped or its state is unreadable"))
    }

    @Test
    fun `an unreadable stopped state is not a go`() {
        stopped = null
        val g = gate()
        g.request(); runPosted()
        assertEquals("unreadable is UNKNOWN: the touch would start a stopped package", 0, touches)
    }

    @Test
    fun `a stopped-state read that throws is not a go either`() {
        val g = OwnerWatchTouch(isAppStopped = { error("no package service") }, touch = { touches++; true }, post = { posted += it }, say = { said += it })
        g.request(); runPosted()
        assertEquals(0, touches)
    }

    @Test
    fun `a second request while one is in flight is dropped`() {
        val g = gate()
        assertTrue(g.request())
        assertFalse("the first has not run yet", g.request())
        assertEquals(1, posted.size)
    }

    @Test
    fun `a failing touch is retried at most three times per death, then not at all`() {
        touchResult = false
        val g = gate()
        repeat(6) { g.request(); runPosted() }
        assertEquals(OwnerWatchTouch.MAX_TOUCHES_PER_DEATH, touches)
    }

    @Test
    fun `a touch that throws is caught, said, and does not wedge the gate`() {
        touchThrows = true
        val g = gate()
        g.request(); runPosted()
        touchThrows = false
        assertTrue("the in-flight mark was released", g.request())
        runPosted()
        assertEquals(2, touches)
        assertTrue(said.any { it.contains("threw") })
    }

    @Test
    fun `an app death gives the next watch a fresh budget`() {
        touchResult = false
        val g = gate()
        repeat(4) { g.request(); runPosted() }
        assertEquals(3, touches)
        g.onAppDied()
        g.request(); runPosted()
        assertEquals(4, touches)
    }
}
