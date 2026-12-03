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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 3, general H1: on Android 12+ `dumpsys adb` prints the keystore as binary XML that system_server has already decoded lossily
 * (the OP9 capture in n15/), so our own `lastConnection` can never be read there. The pairing clock must then come from our own stamps: an absent
 * clock is DUE (never "stop"), a stamped clock decides, an unconfirmed hop is counted, and the notice may post from a stamp with honest wording.
 */
class PairingAbxClockTest {
    private val hour = PairingRefreshPolicy.HOUR_MS
    private val day = 24 * hour
    private val now = 10_000_000_000_000L

    /** The real capture, decoded as the recorder decodes a process's output (UTF-8). */
    private fun fixture(): ByteArray = checkNotNull(javaClass.classLoader?.getResourceAsStream("n15/dumpsys-adb-op9-abx.bin")) { "missing fixture" }.use { it.readBytes() }

    private fun abxRead(): PairingRead = PairingTruth(
        source = object : DumpSource { override fun read(maxBytes: Int) = DumpResult(fixture(), false) },
        ownKey = { "QAAAAKeyOfOurs" },
        log = {},
        nowWall = { now },
    ).read()

    private class World(val clock: MemClock, val env: ScriptEnv, val steps: ScriptSteps)

    private fun world(setup: (MemClock, ScriptEnv, ScriptSteps) -> Unit = { _, _, _ -> }): World {
        val clock = MemClock()
        val env = ScriptEnv(clock, now)
        val steps = object : ScriptSteps(clock) { override fun nowWall() = now + nowMs }
        env.preConnectRead = abxRead()
        steps.truth = ArrayDeque(listOf(abxRead(), abxRead(), abxRead()))
        setup(clock, env, steps)
        return World(clock, env, steps)
    }

    private fun run(w: World, trigger: Trigger) = runBlocking { PairingRefresh.run(trigger, w.env, w.steps, w.clock) }

    @Test
    fun theRealCaptureIsItsOwnCodeNotAGenericUnreadable() {
        assertEquals(PairingRead.Unreadable(PairingRead.Why.BINARY_KEYSTORE), abxRead())
    }

    @Test
    fun anAlarmWithNoClockOnAnAbxPhoneStillHopsAndStartsAClockOfItsOwn() {
        val w = world()
        run(w, Trigger.ALARM)
        assertTrue("the hop ran: ${w.steps.calls}", w.steps.calls.contains("fire"))
        assertNotNull(w.clock.last)
        assertEquals("an unconfirmed hop is its own source", ClockSource.HOP_UNCONFIRMED, w.clock.src)
        assertEquals("the next alarm is a day before the stamped deadline", listOf(w.clock.last!! + 7 * day - day), w.env.rearmed)
    }

    @Test
    fun aCallEndWithNoClockOnAnAbxPhoneHopsTooInsteadOfStoppingForGood() {
        val w = world()
        run(w, Trigger.CALL_END)
        assertTrue("${w.steps.calls}", w.steps.calls.contains("fire"))
        assertEquals(ClockSource.HOP_UNCONFIRMED, w.clock.src)
    }

    @Test
    fun aStampedClockDecidesWhenTheTrueTimeCannotBeRead() {
        val fresh = world { c, _, _ -> c.last = now - 2 * day; c.src = ClockSource.STAMPED }
        run(fresh, Trigger.ALARM)
        assertFalse("not due by our own stamp: ${fresh.steps.calls}", fresh.steps.calls.contains("fire"))
        assertEquals(listOf(now - 2 * day + 6 * day), fresh.env.rearmed)

        val due = world { c, _, _ -> c.last = now - 6 * day - 2 * hour; c.src = ClockSource.STAMPED }
        run(due, Trigger.ALARM)
        assertTrue("due by our own stamp: ${due.steps.calls}", due.steps.calls.contains("fire"))
        assertTrue("restamped at the hop", due.clock.last!! >= now)
    }

    @Test
    fun theNoticePostsFromAStampedClockWhenNoHopSucceededAndSaysItIsNotExact() {
        val w = world { c, _, s ->
            c.last = now - 6 * day - 2 * hour
            c.src = ClockSource.STAMPED
            c.failed = PairingRefreshPolicy.FAILED_NOTICE_AFTER - 1
            s.listenerAfterMs = Long.MAX_VALUE
        }
        run(w, Trigger.ALARM)
        assertEquals("told once, from the stamp", listOf(now - 6 * day - 2 * hour + 7 * day), w.env.noticeDeadlines)
        assertEquals("a guess is worded as a guess", listOf(false), w.env.noticeExact)
    }

    @Test
    fun aProvenClockStillPostsTheExactNotice() {
        val w = world { c, _, s ->
            c.last = now - 6 * day - 2 * hour
            c.src = ClockSource.READ
            c.failed = PairingRefreshPolicy.FAILED_NOTICE_AFTER - 1
            s.listenerAfterMs = Long.MAX_VALUE
            s.truth = ArrayDeque(listOf(PairingRead.Found(now - 6 * day - 2 * hour)))
        }
        run(w, Trigger.ALARM)
        assertEquals(listOf(true), w.env.noticeExact)
    }

    @Test
    fun noNoticeWhenTheLimitIsAssumedWhateverTheClockSource() {
        assertFalse(PairingNoticePolicy.decide(PairingRefreshPolicy.Verdict.RUN, true, 10 * hour, 0L, 5L, limitAssumed = true))
        assertTrue(PairingNoticePolicy.decide(PairingRefreshPolicy.Verdict.RUN, true, 10 * hour, 0L, 5L, limitAssumed = false))
    }

    // ---- the safety net from the clock: an expiry after hops that could not be confirmed counts against the hop ----

    private fun afterUnconfirmedHopExpired(setup: (MemClock) -> Unit = {}): MemClock {
        val c = MemClock().apply { last = now - 8 * day; src = ClockSource.HOP_UNCONFIRMED }
        setup(c)
        PairingClockReset.onPaired(c, now, limitMs = 7 * day) {}
        return c
    }

    @Test
    fun aKeyThatExpiredAfterAnUnconfirmedHopCountsAsAnIneffectiveHopAtTheNextPairing() {
        assertEquals(1, afterUnconfirmedHopExpired().ineffective)
        val twice = afterUnconfirmedHopExpired { it.ineffective = 1 }
        assertEquals(PairingRefreshPolicy.INEFFECTIVE_LIMIT, twice.ineffective)
        val capped = afterUnconfirmedHopExpired { it.ineffective = PairingRefreshPolicy.INEFFECTIVE_LIMIT }
        assertEquals("the cap holds", PairingRefreshPolicy.INEFFECTIVE_LIMIT, capped.ineffective)
        assertEquals("and the new pairing starts a stamped clock", ClockSource.STAMPED, twice.src)
    }

    @Test
    fun theNetStopsHopsAtTheCapJustAsTheProvenOneDoes() {
        val i = PairingRefreshPolicy.Inputs(
            modeActive = true, trigger = Trigger.CALL_END, limitMs = 7 * day, keepPaired = KeepPairedAnswer.KEEP_LIMIT, stayPairedWritten = false, pairingLost = false,
            read = abxRead(), ineffectiveHops = PairingRefreshPolicy.INEFFECTIVE_LIMIT, lastKeyAuthWall = now - 6 * day - 2 * hour, nowWall = now, lastTryWall = 0L,
            callBusy = false, gateRefuses = false, wifiConnected = true, networkTrusted = true, blocked = false, wdOnNotOurs = false, wdUnknownNotOurs = false,
        )
        assertEquals(PairingRefreshPolicy.Verdict.HOP_INEFFECTIVE, PairingRefreshPolicy.decide(i).verdict)
    }

    @Test
    fun anExpiryThatHopsDidNotCauseIsNotBlamedOnThem() {
        assertEquals("a pair() stamp is not a hop", 0, afterUnconfirmedHopExpired { it.src = ClockSource.STAMPED }.ineffective)
        assertEquals("a proven clock is not a guess", 0, afterUnconfirmedHopExpired { it.src = ClockSource.READ }.ineffective)
        assertEquals("hops that failed did not refresh anything", 0, afterUnconfirmedHopExpired { it.failed = 2 }.ineffective)
        assertEquals("hops that were skipped for the network did not either", 0, afterUnconfirmedHopExpired { it.netSkipCount = 1 }.ineffective)
        val early = MemClock().apply { last = now - 3 * day; src = ClockSource.HOP_UNCONFIRMED; ineffective = 1 }
        PairingClockReset.onPaired(early, now, limitMs = 7 * day) {}
        assertEquals("a re-pair before the key could have expired proves nothing", 0, early.ineffective)
    }
}
