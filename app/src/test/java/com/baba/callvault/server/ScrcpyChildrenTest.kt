/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.InputStream
import java.io.OutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrcpyChildrenTest {

    private class FakeProcess(var alive: Boolean) : Process() {
        var forced = false
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() {}
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process { forced = true; alive = false; return this }
        override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean = !alive
    }

    @After
    fun clear() { ScrcpyChildren.killAll() }

    @Test
    fun a_child_that_outlived_its_grace_wait_stays_known_and_is_killed_by_force() {
        val stubborn = FakeProcess(alive = true)
        ScrcpyChildren.add(stubborn)
        ScrcpyChildren.removeIfDead(stubborn)
        assertEquals(1, ScrcpyChildren.knownForTest())
        assertEquals(1, ScrcpyChildren.killAll())
        assertEquals(true, stubborn.forced)
        assertEquals(0, ScrcpyChildren.knownForTest())
    }

    @Test
    fun a_child_that_ended_is_forgotten() {
        val done = FakeProcess(alive = false)
        ScrcpyChildren.add(done)
        ScrcpyChildren.removeIfDead(done)
        assertEquals(0, ScrcpyChildren.knownForTest())
    }
}
