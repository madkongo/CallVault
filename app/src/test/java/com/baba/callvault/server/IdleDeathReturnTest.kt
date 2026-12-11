/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.AppDeathRedelivery.IdleVerdict
import com.baba.callvault.system.health.OemKillText.ExitCause
import com.baba.callvault.system.health.OemKillText.Feature
import com.baba.callvault.system.health.OemKillText.Maker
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

    private val HOUR = 3_600_000L

    @Before @After fun reset() = IdleDeathReturn.forgetForTest()

    private companion object {
        const val START_MS = 1_000_000_000L
    }

    /** A scripted world: [running] is the answer of the process read at each look, in order; the last one repeats. */
    private class World(
        var current: Boolean = true,
        var recording: Boolean = false,
        var stopped: Boolean? = false,
        running: List<Boolean?> = listOf(false),
        var apkGone: Boolean = false,
        /** The stopped flag as read 2 s after the death; null = the same as [stopped]. */
        var stoppedAtDeath: Boolean? = null,
        var exit: ExitInfoRead.Result = ExitInfoRead.Result.UNREADABLE,
        var oemOnly: Boolean = false,
        var providerAnswers: Boolean = true,
        startMs: Long = START_MS,
    ) : IdleDeathReturn.Env {
        private val script = running
        var looks = 0
        var deliveries = 0
        var slept = mutableListOf<Long>()
        var cutAfterSleeps: Int? = null
        val said = mutableListOf<String>()
        var deliverThrows = false
        private var clockMs = startMs
        private var stoppedReads = 0

        override fun isCurrent() = current
        override fun isRecording() = recording
        override fun mainProcessRunning(): Boolean? = script[minOf(looks++, script.size - 1)]
        override fun isStopped(): Boolean? = if (stoppedReads++ == 0 && stoppedAtDeath != null) stoppedAtDeath else stopped
        override fun apkGone() = apkGone
        override fun nowMs() = clockMs
        override fun readExit() = exit
        override fun oemOnly() = oemOnly
        override fun deliver(): Boolean {
            deliveries++
            if (deliverThrows) throw IllegalStateException("provider")
            return providerAnswers
        }
        override fun sleep(ms: Long): Boolean {
            slept += ms
            clockMs += ms
            return cutAfterSleeps?.let { slept.size <= it } ?: true
        }
        override fun say(line: SafeLine) { said += line.render() }
    }

    @Test
    fun `a stopped or unreadable-stopped app is never delivered to`() {
        val stopped = World(stopped = true)
        assertEquals("a stopped app whose exit cannot be read is left alone", IdleVerdict.STOPPED_CAUSE_UNKNOWN, IdleDeathReturn.run(stopped))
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
        assertEquals(listOf(2_000L, 28_000L, 30_000L), world.slept)
    }

    @Test
    fun `an app that never comes back gets three deliveries then stops, waiting 5 then 30 minutes`() {
        val world = World(running = listOf(false))
        assertEquals(IdleVerdict.CAP_DEATH, IdleDeathReturn.run(world))
        assertEquals(3, world.deliveries)
        assertEquals(listOf(2_000L, 28_000L, 30_000L, 300_000L, 30_000L, 1_800_000L, 30_000L), world.slept)
        assertEquals(3, IdleDeathReturn.deliveriesLast24h(START_MS + HOUR))
    }

    @Test
    fun `twelve deliveries in a rolling 24 hours across deaths, then none until they are a day old`() {
        repeat(4) { IdleDeathReturn.run(World(running = listOf(false))) }
        assertEquals(12, IdleDeathReturn.deliveriesLast24h(START_MS + HOUR))
        val fifth = World(running = listOf(false), startMs = START_MS + HOUR)
        assertEquals(IdleVerdict.CAP_DAY, IdleDeathReturn.run(fifth))
        assertEquals(0, fifth.deliveries)
        val nextDay = World(running = listOf(false), startMs = START_MS + 25 * HOUR)
        assertEquals("a recorder that lives for days is not stopped for good", IdleVerdict.CAP_DEATH, IdleDeathReturn.run(nextDay))
        assertEquals(3, nextDay.deliveries)
    }

    @Test
    fun `a death that is superseded during a wait ends the thread without another delivery`() {
        val world = World(running = listOf(false))
        world.cutAfterSleeps = 2
        assertEquals(IdleVerdict.SUPERSEDED, IdleDeathReturn.run(world))
        assertEquals("the first wait finished, the verify wait was cut", 1, world.deliveries)
    }

    @Test
    fun `a delivery that throws is told and counted, and the next look still happens`() {
        val world = World(running = listOf(false, true)).apply { deliverThrows = true }
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(world))
        assertTrue(world.said.any { it.contains("delivery threw") })
        assertEquals(1, IdleDeathReturn.deliveriesLast24h(START_MS + HOUR))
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
        assertEquals(1, IdleDeathReturn.deliveriesLast24h(START_MS + HOUR))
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
        assertEquals(IdleVerdict.CAP_DAY, IdleDeathReturn.run(late))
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

    // ---- BabApps #533: the phone closed the app and left it stopped ----

    private val smartClean = ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN)
    private fun read(cause: ExitCause?, newerUser: Boolean = false) =
        ExitInfoRead.Result(cause, true, newerUser, ExitInfoRead.Source.BINDER, ExitInfoRead.Match.PID, 13, 125)

    private fun phoneKilled(running: List<Boolean?> = listOf(false, true), startMs: Long = START_MS) =
        World(running = running, stopped = true, stoppedAtDeath = true, exit = read(smartClean), startMs = startMs)

    @Test
    fun `a stopped app that the phone closed is delivered to, once, and ends when it runs again`() {
        val world = phoneKilled()
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(world))
        assertEquals(1, world.deliveries)
        assertEquals("the stopped flag is read at 2 s, the decision at 30 s", listOf(2_000L, 28_000L, 30_000L), world.slept)
        assertTrue(world.said.any { it.contains("oem return: verdict RETURN_AFTER_OEM cause OEM_AUTO feature SMART_CLEAN") })
        assertTrue(world.said.any { it.contains("provider answered") })
        assertTrue(world.said.any { it.contains("the app's process is running again") })
    }

    @Test
    fun `a user force stop is left stopped and nothing is delivered`() {
        val world = World(stopped = true, stoppedAtDeath = true, exit = read(ExitCause.User("settings")))
        assertEquals(IdleVerdict.STOPPED_BY_USER, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `a stop that came after the kill is respected`() {
        val world = World(stopped = true, stoppedAtDeath = false, exit = read(smartClean))
        assertEquals(IdleVerdict.STOPPED_AFTER_KILL, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `a stopped read at the death that failed trusts the phone's cause`() {
        val world = World(running = listOf(false, true), stopped = true, stoppedAtDeath = null, exit = read(smartClean))
        // stoppedAtDeath null means "same as stopped"; force the unreadable death-time read through a throwing first read instead.
        val env = object : IdleDeathReturn.Env by world {
            private var first = true
            override fun isStopped(): Boolean? = if (first) { first = false; throw IllegalStateException("pm") } else true
        }
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(env))
        assertEquals(1, world.deliveries)
    }

    @Test
    fun `an exit history that cannot be read leaves the stopped app alone and says so`() {
        val world = World(stopped = true, stoppedAtDeath = true)
        assertEquals(IdleVerdict.STOPPED_CAUSE_UNKNOWN, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
        assertTrue(world.said.any { it.contains("exit history could not be read") })
    }

    @Test
    fun `a newer user stop after the phone's kill is respected`() {
        val world = World(stopped = true, stoppedAtDeath = true, exit = read(smartClean, newerUser = true))
        assertEquals(IdleVerdict.STOPPED_BY_USER, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `a throwing exit read is unreadable, never a delivery`() {
        val env = object : IdleDeathReturn.Env by World(stopped = true, stoppedAtDeath = true) {
            override fun readExit(): ExitInfoRead.Result = throw IllegalStateException("binder")
        }
        assertEquals(IdleVerdict.STOPPED_CAUSE_UNKNOWN, IdleDeathReturn.run(env))
    }

    @Test
    fun `a provider that does not answer is logged as a refused hand-over, distinct from an app that stays down`() {
        val world = phoneKilled(running = listOf(false)).apply { providerAnswers = false }
        assertEquals(IdleVerdict.CAP_DEATH, IdleDeathReturn.run(world))
        assertEquals(3, world.deliveries)
        assertEquals(3, world.said.count { it.contains("did not answer the hand-over") })
        assertTrue(world.said.any { it.contains("provider answered but") }.not())
    }

    @Test
    fun `an app that stays down after an answered hand-over logs the not-back line`() {
        val world = phoneKilled(running = listOf(false))
        assertEquals(IdleVerdict.CAP_DEATH, IdleDeathReturn.run(world))
        assertTrue(world.said.any { it.contains("provider answered but the app's process is still not running") })
    }

    @Test
    fun `the seventh phone-kill return in 24 hours is not made and the cap is told`() {
        repeat(6) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        assertEquals(6, IdleDeathReturn.phoneReturnsLast24h(START_MS + 3 * HOUR))
        val seventh = phoneKilled(startMs = START_MS + 2 * HOUR)
        assertEquals(IdleVerdict.CAP_DAY, IdleDeathReturn.run(seventh))
        assertEquals(0, seventh.deliveries)
        assertTrue(seventh.said.any { it.contains("not bringing the app back again today") })
    }

    @Test
    fun `the cap clears when the returns are a day old`() {
        repeat(6) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        val later = phoneKilled(startMs = START_MS + 26 * HOUR)
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(later))
        assertEquals(1, later.deliveries)
    }

    @Test
    fun `one death's own repeated deliveries do not count against its cap`() {
        repeat(5) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        val sixth = phoneKilled(running = listOf(false), startMs = START_MS + 2 * HOUR)
        assertEquals("all three deliveries of the sixth death are made", IdleVerdict.CAP_DEATH, IdleDeathReturn.run(sixth))
        assertEquals(3, sixth.deliveries)
    }

    @Test
    fun `a death within 10 minutes of the last return doubles the first wait`() {
        IdleDeathReturn.run(phoneKilled())
        val bounced = phoneKilled(startMs = START_MS + 3 * 60_000L)
        IdleDeathReturn.run(bounced)
        assertEquals(listOf(2_000L, 58_000L, 30_000L), bounced.slept)
        val third = phoneKilled(startMs = START_MS + 6 * 60_000L)
        IdleDeathReturn.run(third)
        assertEquals("120 s in all", listOf(2_000L, 118_000L, 30_000L), third.slept)
    }

    @Test
    fun `an ordinary idle death far from our last return waits the usual 30 seconds`() {
        IdleDeathReturn.run(phoneKilled())
        val later = phoneKilled(startMs = START_MS + 40 * 60_000L)
        IdleDeathReturn.run(later)
        assertEquals(listOf(2_000L, 28_000L, 30_000L), later.slept)
    }

    @Test
    fun `the shizuku host leaves an ordinary idle death alone but still returns after a phone kill`() {
        val ordinary = World(oemOnly = true)
        assertEquals(IdleVerdict.LEAVE_ALONE, IdleDeathReturn.run(ordinary))
        assertEquals(0, ordinary.deliveries)
        val phone = phoneKilled().apply { oemOnly = true }
        assertEquals(IdleVerdict.RUNNING, IdleDeathReturn.run(phone))
        assertEquals(1, phone.deliveries)
    }

    @Test
    fun `the always-on lines of the new decisions carry no text of the exit`() {
        val world = phoneKilled()
        IdleDeathReturn.run(world)
        assertTrue(world.said.none { it.contains("SmartClean") || it.contains("iAware") })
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
        assertFalse(IdleDeathReturn.deliveriesLast24h(START_MS + HOUR) > 0)
    }

    // ---- review round 2 (BabApps #533) ----

    @Test
    fun `the first death of a recorder process says its day counts began at zero, once`() {
        val first = phoneKilled()
        IdleDeathReturn.run(first)
        assertEquals(1, first.said.count { it.contains("its 24 h return counts begin at zero") })
        val second = phoneKilled(startMs = START_MS + 5 * HOUR)
        IdleDeathReturn.run(second)
        assertEquals("told once per process, not per death", 0, second.said.count { it.contains("begin at zero") })
    }

    @Test
    fun `the recorder's numbers for the app are the stamps it keeps`() {
        repeat(2) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        val fact = IdleDeathReturn.fact(START_MS + HOUR, processAgeMs = 7_200_000L)
        assertEquals(2, fact.returns24)
        assertFalse(fact.capped)
        assertEquals(7_200L, fact.processAgeS)
        assertTrue("the last return is seconds before the asked time", fact.lastReturnAgeS!! in 1..HOUR / 1000)
        assertEquals(OemReturnFactNone, IdleDeathReturn.fact(START_MS + 30 * HOUR, 0L).returns24)
    }

    private val OemReturnFactNone = 0

    @Test
    fun `the cap is capped on the recorder's own count`() {
        repeat(6) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        assertTrue(IdleDeathReturn.fact(START_MS + 3 * HOUR, 0L).capped)
    }

    @Test
    fun `a read that throws an interrupt keeps the interrupt and leaves the stopped app alone (Kotlin M1)`() {
        val env = object : IdleDeathReturn.Env by World(stopped = true, stoppedAtDeath = true) {
            override fun readExit(): ExitInfoRead.Result = throw InterruptedException("newer death")
        }
        try {
            assertEquals(IdleVerdict.STOPPED_CAUSE_UNKNOWN, IdleDeathReturn.run(env))
            assertTrue("the stop signal is not swallowed", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `every failed route of the exit read is one line with its route and its exception class (GP-M4)`() {
        val failedRoutes = ExitInfoRead.Result.UNREADABLE.copy(
            attempts = listOf(
                ExitInfoRead.Attempt(ExitInfoRead.Source.BINDER, ExitInfoRead.Outcome.THREW, SecurityException("x")),
                ExitInfoRead.Attempt(ExitInfoRead.Source.DUMPSYS, ExitInfoRead.Outcome.EMPTY),
            ),
        )
        val world = World(stopped = true, stoppedAtDeath = true, exit = failedRoutes)
        IdleDeathReturn.run(world)
        assertTrue(world.said.toString(), world.said.any { it.contains("exit history by BINDER failed with") && it.contains("SecurityException") })
        assertTrue(world.said.toString(), world.said.any { it.contains("exit history by DUMPSYS gave nothing to use (EMPTY)") })
        assertTrue(world.said.any { it.contains("exit history could not be read") })
    }

    @Test
    fun `a record found by time only is read once more after a short wait before the app is returned (Kotlin L1)`() {
        val byTime = read(smartClean).copy(match = ExitInfoRead.Match.TIME)
        val world = World(running = listOf(false, true), stopped = true, stoppedAtDeath = true, exit = byTime)
        var reads = 0
        val env = object : IdleDeathReturn.Env by world {
            override fun readExit(): ExitInfoRead.Result { reads++; return if (reads == 1) byTime else read(ExitCause.User("settings")) }
        }
        assertEquals("the second read found the user's stop that landed late", IdleVerdict.STOPPED_BY_USER, IdleDeathReturn.run(env))
        assertEquals(2, reads)
        assertEquals(0, world.deliveries)
        assertTrue(world.said.any { it.contains("matched by time only") })
    }

    @Test
    fun `a record found by process id is read once`() {
        val world = phoneKilled()
        var reads = 0
        val env = object : IdleDeathReturn.Env by world {
            override fun readExit(): ExitInfoRead.Result { reads++; return world.exit }
        }
        IdleDeathReturn.run(env)
        assertEquals(1, reads)
    }

    @Test
    fun `the spent cap is told by the recorder itself, once in six hours, and only a posted notice counts as told (GP-M3)`() {
        repeat(6) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        var told = 0
        var answer = IdleDeathReturn.CapTold.NOT_POSTED_UNCONFIRMED
        fun capDeath(at: Long): World {
            val w = phoneKilled(startMs = at)
            val env = object : IdleDeathReturn.Env by w {
                override fun tellCapSpent(returns: Int): IdleDeathReturn.CapTold { told++; return answer }
            }
            assertEquals(IdleVerdict.CAP_DAY, IdleDeathReturn.run(env))
            return w
        }
        val failedTry = capDeath(START_MS + 2 * HOUR)
        assertEquals(1, told)
        assertTrue(failedTry.said.any { it.contains("recorder's own notice to the user: NOT_POSTED_UNCONFIRMED") })
        answer = IdleDeathReturn.CapTold.POSTED
        val posted = capDeath(START_MS + 2 * HOUR + 10 * 60_000L)
        assertEquals("a failed post is tried again at the next death", 2, told)
        assertTrue(posted.said.any { it.contains("recorder's own notice to the user: POSTED") })
        capDeath(START_MS + 3 * HOUR)
        assertEquals("posted less than six hours ago: not again", 2, told)
        capDeath(START_MS + 9 * HOUR)
        assertEquals("six hours later it is told again while the cap still holds", 3, told)
    }

    @Test
    fun `an env with no way to post says so and the death still ends as capped`() {
        repeat(6) { IdleDeathReturn.run(phoneKilled(startMs = START_MS + it * 20 * 60_000L)) }
        val seventh = phoneKilled(startMs = START_MS + 2 * HOUR)
        assertEquals(IdleVerdict.CAP_DAY, IdleDeathReturn.run(seventh))
        assertTrue(seventh.said.any { it.contains("recorder's own notice to the user: NO_ROUTE") })
    }

    @Test
    fun `after a phone-kill return the Shizuku host keeps trying like the standalone one (GP-L4)`() {
        val world = World(running = listOf(false), stopped = true, stoppedAtDeath = true, exit = read(smartClean), oemOnly = true)
        val env = object : IdleDeathReturn.Env by world {
            override fun deliver(): Boolean = world.deliver().also { world.stopped = false }
        }
        assertEquals(IdleVerdict.CAP_DEATH, IdleDeathReturn.run(env))
        assertEquals(3, world.deliveries)
        assertFalse(world.said.any { it.contains("leaving the app alone") })
    }

    @Test
    fun `the Shizuku host still leaves an ordinary idle death alone`() {
        val world = World(running = listOf(false), stopped = false, oemOnly = true)
        assertEquals(IdleVerdict.LEAVE_ALONE, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `a newer death during the settle wait makes the read unreadable, so nothing is delivered (R2-3)`() {
        val byTime = read(smartClean).copy(match = ExitInfoRead.Match.TIME)
        val world = World(running = listOf(false), stopped = true, stoppedAtDeath = true, exit = byTime)
        world.cutAfterSleeps = 2 // the 2 s read and the first wait pass; the settle wait is cut
        assertEquals(IdleVerdict.STOPPED_CAUSE_UNKNOWN, IdleDeathReturn.run(world))
        assertEquals(0, world.deliveries)
    }

    @Test
    fun `a death superseded while the exit was being read is not delivered to (R2-3)`() {
        val world = phoneKilled()
        var superseded = false
        val env = object : IdleDeathReturn.Env by world {
            override fun isCurrent() = !superseded
            override fun readExit(): ExitInfoRead.Result { superseded = true; return world.exit }
        }
        assertEquals(IdleVerdict.SUPERSEDED, IdleDeathReturn.run(env))
        assertEquals(0, world.deliveries)
    }

    // ---- round 4: every branch logs why it ended ----

    @Test
    fun `a death replaced by a newer one says so, whichever wait it was cut in`() {
        for (cut in 0..2) {
            val world = phoneKilled().apply { cutAfterSleeps = cut }
            assertEquals("cut after $cut sleeps", IdleVerdict.SUPERSEDED, IdleDeathReturn.run(world))
            assertEquals("cut after $cut sleeps: one end line, naming why", 1, world.said.count { it.contains("a newer death took over; this wait ends") })
            IdleDeathReturn.forgetForTest()
        }
    }

    @Test
    fun `a death that ends by another route still logs exactly one end line`() {
        val world = World(running = listOf(true))
        IdleDeathReturn.run(world)
        assertEquals(1, world.said.count { it.contains("the app's process is running again") || it.contains("is running") })
    }
}
