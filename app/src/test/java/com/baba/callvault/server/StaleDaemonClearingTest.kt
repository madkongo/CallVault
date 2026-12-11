/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.server.StaleDaemonClearing.Env
import com.baba.callvault.server.StaleDaemonClearing.Staging
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleDaemonClearingTest {

    private class FakeEnv(
        val growing: Boolean,
        val inCallValue: Boolean? = true,
        val probe: String? = "27774 app_process / com.baba.callvault.server.RecorderServer \ncv-end\n",
        var spareOk: Boolean = true,
        val orphanEnded: Boolean = false,
        /** What the scan prints after the kill: by default the daemon is gone. */
        val probeAfterKill: String? = "cv-end\n",
    ) : Env {
        override fun pause(ms: Long) = Unit
        var spared = 0
        val warnings = mutableListOf<String>()
        override fun warn(line: SafeLine) { warnings += line.render() }
        override fun spareAllowed(inCall: Boolean?) = spareOk
        override fun noteSpared() { spared++ }
        override fun orphanCallEnded() = orphanEnded
        var kills = 0
        var probes = 0
        val lines = mutableListOf<String>()
        override fun staging() = Staging("/s/x.ogg", growing, SafeLine.of(RecorderLines.RS_SDC_DETAIL_MISSING))
        override fun inCall() = inCallValue
        override fun probeOutput(): String? { probes++; return if (kills > 0) probeAfterKill else probe }
        override fun kill() { kills++ }
        override fun log(line: SafeLine) { lines += line.render() }
    }

    @Test
    fun `a recording daemon is spared, nothing is killed and the caller must not launch`() {
        val env = FakeEnv(growing = true)
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
        assertTrue(env.lines.any { it.contains("27774") && it.contains("not killing") })
    }

    @Test
    fun `an idle daemon is killed and the caller may launch`() {
        val env = FakeEnv(growing = false)
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
        assertEquals("no scan is needed when nothing is being recorded", 0, env.probes)
    }

    @Test
    fun `a growing file but no daemon found is killed-and-launched, never spared`() {
        val env = FakeEnv(growing = true, probe = "cv-end\n")
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
    }

    @Test
    fun `a daemon that survives the rechecks is killed hard, and one that survives that too still never reads as spared`() {
        val alive = "27774 app_process / com.baba.callvault.server.RecorderServer \ncv-end\n"
        val hard = mutableListOf<List<Int>>()
        val env = object : Env by FakeEnv(growing = true, inCallValue = false) {
            private var killed = false
            override fun kill() { killed = true }
            override fun killHard(pids: List<Int>) { hard += pids }
            override fun probeOutput(): String? = if (!killed) alive else alive // never leaves
            override fun pause(ms: Long) = Unit
            val warned = mutableListOf<String>()
            override fun warn(line: SafeLine) { warned += line.render() }
        }
        assertTrue("the launch goes on: false would be read as a spared recording daemon", StaleDaemonClearing.clear(env))
        assertEquals(listOf(listOf(27774)), hard)
        assertTrue(env.warned.any { it.contains("1 killed daemon") && !it.contains("27774") })
    }

    @Test
    fun `a daemon that only the hard kill removes lets the launch go ahead quietly`() {
        val alive = "27774 app_process / com.baba.callvault.server.RecorderServer \ncv-end\n"
        var hardKilled = false
        val env = object : Env by FakeEnv(growing = true, inCallValue = false) {
            private var killed = false
            override fun kill() { killed = true }
            override fun killHard(pids: List<Int>) { hardKilled = true }
            override fun probeOutput(): String? = if (killed && hardKilled) "cv-end\n" else alive
            override fun pause(ms: Long) = Unit
        }
        assertTrue(StaleDaemonClearing.clear(env))
        assertTrue(hardKilled)
    }

    @Test
    fun `a daemon that leaves the scan on the second recheck lets the launch go ahead`() {
        val alive = "27774 app_process / com.baba.callvault.server.RecorderServer \ncv-end\n"
        var scans = 0
        val env = object : Env by FakeEnv(growing = true, inCallValue = false) {
            private var killed = false
            override fun kill() { killed = true }
            override fun probeOutput(): String? = if (!killed) alive else if (++scans < 2) alive else "cv-end\n"
            override fun pause(ms: Long) = Unit
        }
        assertTrue(StaleDaemonClearing.clear(env))
    }

    @Test
    fun `an unreadable recheck keeps today's answer and logs it`() {
        val env = FakeEnv(growing = true, inCallValue = false, probeAfterKill = null)
        assertTrue(StaleDaemonClearing.clear(env))
        assertTrue(env.lines.any { it.contains("could not be read again") })
    }

    @Test
    fun `a failed scan during a growing session spares and says so`() {
        val env = FakeEnv(growing = true, probe = null)
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
        assertTrue(env.lines.any { it.contains("unknown") })
    }

    @Test
    fun `an unreadable call state is logged`() {
        val env = FakeEnv(growing = true, inCallValue = null)
        StaleDaemonClearing.clear(env)
        assertTrue(env.lines.any { it.contains("call state unreadable") })
    }

    @Test
    fun `the kill branch is logged with the call state`() {
        val env = FakeEnv(growing = false, inCallValue = false)
        StaleDaemonClearing.clear(env)
        assertTrue(env.lines.any { it.contains("killing") && it.contains("inCall=false") })
    }

    @Test
    fun `a withdrawn spare kills the daemon with a warning`() {
        val env = FakeEnv(growing = true, spareOk = false)
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
        assertEquals(0, env.spared)
        assertTrue(env.warnings.any { it.contains("Not sparing") })
    }

    @Test
    fun `a spare is remembered`() {
        val env = FakeEnv(growing = true)
        StaleDaemonClearing.clear(env)
        assertEquals(1, env.spared)
    }

    @Test
    fun `killing a recording orphan after the call warns that the file will be unfinalised`() {
        val env = FakeEnv(growing = true, inCallValue = false)
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
        assertTrue(env.warnings.any { it.contains("unfinalised") && it.contains("rescue expected") })
    }

    @Test
    fun `a growing file of an earlier call is killed when a different call is up`() {
        val env = FakeEnv(growing = true, inCallValue = true, orphanEnded = true)
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
        assertEquals(0, env.spared)
        assertTrue(env.warnings.any { it.contains("unfinalised") })
    }

    @Test
    fun `a restart in the middle of the same call still spares the daemon`() {
        val env = FakeEnv(growing = true, inCallValue = true, orphanEnded = false)
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
    }
}
