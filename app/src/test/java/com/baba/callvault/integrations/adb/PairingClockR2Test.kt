/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 2, general H1 + M5: the pairing clock is built (stamp at pair(), the T1 read saved, the alarm reads after it connects and
 * decides again), an absent clock leads to a read and never to a hop, failed hops back off and are told, and the notice is posted only on proof.
 */
class PairingClockR2Test {
    private val hour = PairingRefreshPolicy.HOUR_MS
    private val day = 24 * hour
    private val now = 10_000_000_000_000L

    private class World(val clock: MemClock, val env: ScriptEnv, val steps: ScriptSteps)

    private fun world(setup: (MemClock, ScriptEnv, ScriptSteps) -> Unit = { _, _, _ -> }): World {
        val clock = MemClock()
        val env = ScriptEnv(clock, now)
        val steps = object : ScriptSteps(clock) {
            override fun nowWall() = now + nowMs
        }
        setup(clock, env, steps)
        return World(clock, env, steps)
    }

    private fun alarm(w: World) = runBlocking { PairingRefresh.run(Trigger.ALARM, w.env, w.steps, w.clock) }

    // ---- (a) the first alarm after an upgrade: the clock is absent, the read decides ----

    @Test
    fun anAbsentClockPlansARead_notAHopSoonAfterAnUpgrade() {
        val w = world()
        PairingRefresh.plan(w.env, w.clock)
        assertEquals(listOf(now + hour), w.env.rearmed)
    }

    @Test
    fun theAlarmReadsAfterItConnectsAndDoesNotFireWhenThePairingIsFresh() {
        val w = world { _, _, s -> s.truth = ArrayDeque(listOf(PairingRead.Found(now - day))) }
        alarm(w)
        assertEquals("wd, read, then release: no tcpip", listOf("wd", "read", "finish-gate", "release-wd"), w.steps.calls.filter { it != "recorder" })
        assertEquals("the read is the clock", now - day, w.clock.last)
        assertEquals(ClockSource.READ, w.clock.src)
        assertEquals("the next alarm is a day before the deadline", listOf(now - day + 7 * day - day), w.env.rearmed)
    }

    @Test
    fun anUnreadablePairingTimeWithNoClockIsNotAReasonToHop() {
        val w = world()
        alarm(w)
        assertFalse(w.steps.calls.contains("fire"))
        assertEquals(1, w.clock.unknown)
        assertEquals("a day later, not an hour", listOf(now + day), w.env.rearmed)
        assertTrue(w.steps.calls.contains("release-wd"))
    }

    @Test
    fun theUnknownReadsStopAfterTheLimitAndTheAlarmIsCancelled() {
        val w = world { c, _, _ -> c.unknown = PairingRefreshPolicy.UNKNOWN_READS_LIMIT - 1 }
        alarm(w)
        assertEquals(PairingRefreshPolicy.UNKNOWN_READS_LIMIT, w.clock.unknown)
        assertTrue("no alarm is left to wake the phone for nothing", w.env.rearmed.isEmpty())
    }

    @Test
    fun aT1WithNoClockAndNoReadDoesNotHopEither() {
        val w = world()
        runBlocking { PairingRefresh.run(Trigger.CALL_END, w.env, w.steps, w.clock) }
        assertFalse(w.steps.calls.contains("fire"))
    }

    // ---- (b) a hop that keeps failing does not retry every hour for ever ----

    @Test
    fun aFailedHopBacksOffLongerEachTimeAndIsCounted() {
        val w = world { c, _, s -> c.last = now - 6 * day - 2 * hour; c.src = ClockSource.STAMPED; s.listenerAfterMs = Long.MAX_VALUE }
        alarm(w)
        assertEquals(1, w.clock.failed)
        val first = w.env.rearmed.last() - now
        w.clock.tried = 0L
        alarm(w)
        val second = w.env.rearmed.last() - now
        assertEquals(2, w.clock.failed)
        assertTrue("1h then longer: $first -> $second", first >= hour && second > first)
        assertTrue("capped", PairingRefreshPolicy.backoffMs(50) <= 8 * hour)
    }

    @Test
    fun theBackoffNeverAllowsMoreThanAFewTriesADay() {
        val perDay = (0..10).map { PairingRefreshPolicy.backoffMs(it) }.last()
        assertTrue("at most 3 tries in a day once it keeps failing", day / perDay <= 3)
    }

    @Test
    fun aHopThatWorksResetsTheFailureCount() {
        val w = world { c, _, s -> c.last = now - 6 * day - 2 * hour; c.failed = 2; s.truth = ArrayDeque(listOf(PairingRead.Found(now - 6 * day - 2 * hour), PairingRead.Found(now))) }
        alarm(w)
        assertEquals(0, w.clock.failed)
    }

    @Test
    fun afterTheFailuresTheUserIsToldOnceInTheLastDayAndOnlyOnProof() {
        val w = world { c, _, s ->
            c.last = now - 6 * day - 2 * hour // inside the last day
            c.src = ClockSource.READ
            c.failed = PairingRefreshPolicy.FAILED_NOTICE_AFTER - 1
            s.listenerAfterMs = Long.MAX_VALUE
        }
        alarm(w)
        assertEquals("told once, with the proven deadline", listOf(now - 6 * day - 2 * hour + 7 * day), w.env.noticeDeadlines)
        w.clock.tried = 0L
        alarm(w)
        assertEquals("once per pairing time", 1, w.env.noticeDeadlines.size)
    }

    // ---- M5: no notice on the clock guess alone ----

    @Test
    fun aStampedClockNeverPostsTheNotice() {
        val w = world { c, _, s ->
            c.last = now - 6 * day - 2 * hour
            c.src = ClockSource.STAMPED
            c.failed = PairingRefreshPolicy.FAILED_NOTICE_AFTER
            s.listenerAfterMs = Long.MAX_VALUE
        }
        alarm(w)
        assertTrue("a guess is not proof: ${w.env.noticeDeadlines}", w.env.noticeDeadlines.isEmpty())
    }

    @Test
    fun aLimitReadAsZeroWithoutOurWriteIsUnknownSoHopsRunButNoNoticeIsPosted() {
        val w = world { c, e, s ->
            e.limit = PairingRefreshPolicy.ANDROID_DEFAULT_LIMIT_MS // what effectiveLimitMs gives for an assumed limit
            c.last = now - 6 * day - 2 * hour
            c.src = ClockSource.READ
            c.failed = PairingRefreshPolicy.FAILED_NOTICE_AFTER
            s.listenerAfterMs = Long.MAX_VALUE
        }
        val limitZero = PairingRefreshPolicy.Inputs(
            modeActive = true, trigger = Trigger.ALARM, limitMs = 0L, keepPaired = KeepPairedAnswer.STAY_PAIRED, stayPairedWritten = false, pairingLost = false,
            read = PairingRead.Found(now - 6 * day - 2 * hour), ineffectiveHops = 0, lastKeyAuthWall = null, nowWall = now, lastTryWall = 0L, callBusy = false,
            gateRefuses = false, wifiConnected = true, networkTrusted = true, blocked = false, wdOnNotOurs = false, wdUnknownNotOurs = false,
        )
        val d = PairingRefreshPolicy.decide(limitZero)
        assertEquals("harmless: a hop is allowed", PairingRefreshPolicy.Verdict.RUN, d.verdict)
        assertTrue(d.limitAssumed)
        assertFalse(PairingNoticePolicy.decide(PairingRefreshPolicy.Verdict.RUN, true, 10 * hour, 0L, 5L, proven = true, limitAssumed = true))
        assertTrue(PairingNoticePolicy.decide(PairingRefreshPolicy.Verdict.RUN, true, 10 * hour, 0L, 5L, proven = true, limitAssumed = false))
        assertFalse(PairingNoticePolicy.decide(PairingRefreshPolicy.Verdict.RUN, true, 10 * hour, 0L, 5L, proven = false, limitAssumed = false))
        assertTrue(w.env.noticeDeadlines.isEmpty())
    }

    // ---- (c) a re-pair: the stale clock must not end the alarm ----

    @Test
    fun aStaleClockAfterARePairIsReplacedByTheReadTheAlarmTakes() {
        // The old pairing's value says the deadline is long past (TOO_CLOSE is terminal); the new pairing's entry says it is fresh.
        val w = world { c, _, s -> c.last = now - 30 * day; c.src = ClockSource.READ; s.truth = ArrayDeque(listOf(PairingRead.Found(now - hour))) }
        alarm(w)
        assertFalse(w.steps.calls.contains("fire"))
        assertEquals(now - hour, w.clock.last)
        assertEquals("not cancelled: the alarm is planned from the true time", listOf(now - hour + 6 * day), w.env.rearmed)
        assertEquals(0, w.env.cancelled)
    }

    @Test
    fun pairingStampsTheClockResetsTheCountersAndDropsTheOldNotice() {
        val clock = MemClock().apply { last = now - 30 * day; src = ClockSource.READ; ineffective = 2; failed = 3; unknown = 2; noticed = 5L; tries = 2 }
        var cleared = 0
        PairingClockReset.onPaired(clock, now) { cleared++ }
        assertEquals(now, clock.last)
        assertEquals(ClockSource.STAMPED, clock.src)
        assertEquals(0, clock.ineffective)
        assertEquals(0, clock.failed)
        assertEquals(0, clock.unknown)
        assertEquals(0L, clock.noticed)
        assertEquals("an open listener is not forgotten by a re-pair", 2, clock.tries)
        assertEquals(1, cleared)
    }

    @Test
    fun anAppUpdateResetsTheFailureCounters() {
        val clock = MemClock().apply { ineffective = 2; failed = 3; unknown = 2 }
        PairingClockReset.onAppUpdated(clock)
        assertEquals(0, clock.ineffective)
        assertEquals(0, clock.failed)
        assertEquals(0, clock.unknown)
    }

    // ---- the T1 read is saved ----

    @Test
    fun theReadATakenBeforeAnythingElseIsSavedAsTheClockEvenWhenNoHopFollows() {
        val w = world { _, e, _ -> e.preConnectRead = PairingRead.Found(now - day) }
        runBlocking { PairingRefresh.run(Trigger.CALL_END, w.env, w.steps, w.clock) }
        assertEquals(now - day, w.clock.last)
        assertEquals(ClockSource.READ, w.clock.src)
        assertNull(w.steps.calls.firstOrNull { it == "fire" })
    }
}
