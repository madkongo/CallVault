/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.AppDeathRedelivery.IdleVerdict
import com.baba.callvault.utils.safelog.SafeLine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** W3-G07 §5.2: the idle branch's rules, with fakes for the stopped state, the process list and a clock (no real waiting). */
class IdleDeathReturnTest {

    @get:Rule val tmp = TemporaryFolder()

    @Before @After fun reset() = IdleDeathReturn.forgetForTest()

    /** A scripted world: [running] is the answer of the process read at each look, in order; the last one repeats. */
    private class World(
        var current: Boolean = true,
        var recording: Boolean = false,
        var stopped: Boolean? = false,
        running: List<Boolean?> = listOf(false),
        var apkGone: Boolean = false,
    ) : IdleDeathReturn.Env {
        private val script = running
        var looks = 0
        var deliveries = 0
        var slept = mutableListOf<Long>()
        var cutAfterSleeps: Int? = null
        val said = mutableListOf<String>()
        var deliverThrows = false

        override fun isCurrent() = current
        override fun isRecording() = recording
        override fun mainProcessRunning(): Boolean? = script[minOf(looks++, script.size - 1)]
        override fun isStopped() = stopped
        override fun apkGone() = apkGone
        override fun deliver(): Boolean {
            deliveries++
            if (deliverThrows) throw IllegalStateException("provider")
            return true
        }
        override fun sleep(ms: Long): Boolean {
            slept += ms
            return cutAfterSleeps?.let { slept.size <= it } ?: true
        }
        override fun say(line: SafeLine) { said += line.render() }
    }

    @Test
    fun `a stopped or unreadable-stopped app is never delivered to`() {
        val stopped = World(stopped = true)
        assertEquals(IdleVerdict.STOPPED, IdleDeathReturn.run(stopped))
        assertEquals(0, stopped.deliveries)
        val unknown = World(stopped = null)
        assertEquals(IdleVerdict.STOPPED_UNKNOWN, IdleDeathReturn.run(unknown))
        assertEquals(0, unknown.deliveries)
    }

    @Test
    fun `a running or unreadable process list means no delivery`() {
        val running = World(running = listOf(true))
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(running))
        assertEquals(0, running.deliveries)
        val unreadable = World(running = listOf(null))
        assertEquals(IdleVerdict.PROC_UNREADABLE, IdleDeathReturn.run(unreadable))
        assertEquals(0, unreadable.deliveries)
        assertEquals("told once", 1, unreadable.said.count { it.contains("process list is unreadable") })
        val again = World(running = listOf(null))
        IdleDeathReturn.run(again)
        assertEquals("not told again in the same recorder lifetime", 0, again.said.count { it.contains("process list is unreadable") })
    }

    @Test
    fun `a recording at the deadline drops the idle wake, a newer death supersedes it`() {
        val recording = World(recording = true)
        assertEquals(IdleVerdict.RECORDING, IdleDeathReturn.run(recording))
        assertEquals(0, recording.deliveries)
        val newer = World(current = false)
        assertEquals(IdleVerdict.SUPERSEDED, IdleDeathReturn.run(newer))
        assertEquals(0, newer.deliveries)
    }

    @Test
    fun `the first look is after 30 seconds and one delivery that brings the app back ends it`() {
        val world = World(running = listOf(false, true))
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(world))
        assertEquals(1, world.deliveries)
        assertEquals(listOf(30_000L, 30_000L), world.slept)
    }

    @Test
    fun `an app that never comes back gets three deliveries then stops, waiting 5 then 30 minutes`() {
        val world = World(running = listOf(false))
        assertEquals(IdleVerdict.CAP_DEATH, IdleDeathReturn.run(world))
        assertEquals(3, world.deliveries)
        assertEquals(listOf(30_000L, 30_000L, 300_000L, 30_000L, 1_800_000L, 30_000L), world.slept)
        assertEquals(3, IdleDeathReturn.lifetimeDeliveries())
    }

    @Test
    fun `twelve deliveries per recorder lifetime across deaths, then none`() {
        repeat(4) { IdleDeathReturn.run(World(running = listOf(false))) }
        assertEquals(12, IdleDeathReturn.lifetimeDeliveries())
        val fifth = World(running = listOf(false))
        assertEquals(IdleVerdict.CAP_LIFETIME, IdleDeathReturn.run(fifth))
        assertEquals(0, fifth.deliveries)
    }

    @Test
    fun `a death that is superseded during a wait ends the thread without another delivery`() {
        val world = World(running = listOf(false))
        world.cutAfterSleeps = 1
        assertEquals(IdleVerdict.SUPERSEDED, IdleDeathReturn.run(world))
        assertEquals("the first wait finished, the verify wait was cut", 1, world.deliveries)
    }

    @Test
    fun `a delivery that throws is told and counted, and the next look still happens`() {
        val world = World(running = listOf(false, true)).apply { deliverThrows = true }
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(world))
        assertTrue(world.said.any { it.contains("delivery threw") })
        assertEquals(1, IdleDeathReturn.lifetimeDeliveries())
    }

    @Test
    fun `a read that throws is unknown, never absent`() {
        val env = object : IdleDeathReturn.Env by World() {
            override fun mainProcessRunning(): Boolean? = throw IllegalStateException("x")
        }
        assertEquals(IdleVerdict.PROC_UNREADABLE, IdleDeathReturn.run(env))
    }

    // ---- G04-D2 §2.11: a stale recorder (its APK is gone) hands its binder to a running NEW app, once per death ----

    @Test
    fun `a running app and a recorder whose apk is gone gets exactly one delivery, then RUNNING ends it`() {
        val world = World(running = listOf(true), apkGone = true)
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(world))
        assertEquals(1, world.deliveries)
        assertEquals(1, IdleDeathReturn.lifetimeDeliveries())
    }

    @Test
    fun `a running app with this recorder's apk still there is left alone as before`() {
        val world = World(running = listOf(true), apkGone = false)
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `the stale delivery never reopens a force-stopped app, never runs while recording, and counts against the lifetime cap`() {
        val stopped = World(running = listOf(true), apkGone = true, stopped = true)
        assertEquals(IdleVerdict.STOPPED, IdleDeathReturn.run(stopped))
        assertEquals(0, stopped.deliveries)
        val rec = World(running = listOf(true), apkGone = true, recording = true)
        assertEquals(IdleVerdict.RECORDING, IdleDeathReturn.run(rec))
        assertEquals(0, rec.deliveries)
        repeat(12) { IdleDeathReturn.run(World(running = listOf(true), apkGone = true)) }
        val late = World(running = listOf(true), apkGone = true)
        assertEquals(IdleVerdict.CAP_LIFETIME, IdleDeathReturn.run(late))
        assertEquals(0, late.deliveries)
    }

    @Test
    fun `an unreadable process list is still no delivery even when the apk is gone`() {
        val world = World(running = listOf(null), apkGone = true)
        assertEquals(IdleVerdict.PROC_UNREADABLE, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `the pure verdict delivers a running app only on the first look of a death and only when the apk is gone`() {
        assertEquals(IdleVerdict.DELIVER, AppDeathRedelivery.idleVerdict(true, false, true, false, 0, 0, apkGone = true))
        assertEquals(IdleVerdict.RUNNING, AppDeathRedelivery.idleVerdict(true, false, true, false, 1, 0, apkGone = true))
        assertEquals(IdleVerdict.RUNNING, AppDeathRedelivery.idleVerdict(true, false, true, false, 0, 0, apkGone = false))
    }

    // ---- the /proc read ----

    private fun proc(vararg entries: Pair<String, String?>): File {
        val dir = tmp.newFolder()
        entries.forEach { (pid, cmdline) ->
            val d = File(dir, pid).apply { mkdirs() }
            if (cmdline != null) File(d, "cmdline").writeBytes(cmdline.toByteArray() + 0 + "arg".toByteArray())
        }
        return dir
    }

    @Test
    fun `only a process named exactly the package counts, not the copier or the locked process`() {
        val pkg = "com.baba.callvault"
        assertEquals(false, IdleDeathReturn.ProcessList.mainRunning(pkg, proc("1" to "$pkg:drive", "2" to "$pkg:locked", "3" to "system_server", "4" to "${pkg}x")))
        assertEquals(true, IdleDeathReturn.ProcessList.mainRunning(pkg, proc("1" to "$pkg:drive", "9" to pkg)))
    }

    @Test
    fun `names that are not pids are skipped, an unreadable list is unknown`() {
        val pkg = "com.baba.callvault"
        assertEquals("non-pid names are skipped", false, IdleDeathReturn.ProcessList.mainRunning(pkg, proc("self" to "x", "net" to pkg)))
        assertNull(IdleDeathReturn.ProcessList.mainRunning(pkg, File(tmp.root, "missing")))
        assertNull("a pid directory that exists with no readable cmdline might have been the app", IdleDeathReturn.ProcessList.mainRunning(pkg, proc("5" to null)))
    }

    @Test
    fun `a cmdline that cannot be opened for another reason leaves the answer unknown`() {
        val pkg = "com.baba.callvault"
        val dir = proc("7" to pkg.replace("callvault", "other"))
        File(dir, "7/cmdline").apply { delete(); mkdirs() } // a directory where the file should be: reading it fails, the pid still exists
        assertNull(IdleDeathReturn.ProcessList.mainRunning(pkg, dir))
        assertFalse(IdleDeathReturn.lifetimeDeliveries() > 0)
    }
}
