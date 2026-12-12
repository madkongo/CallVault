/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Inputs
import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496, design E2 §1.3 (every row, first match wins) and round 3 M2.4 (the hop is for users who declined "Stay paired"). */
class PairingRefreshPolicyTest {

    private val now = 10_000_000_000_000L
    private val day = 24 * PairingRefreshPolicy.HOUR_MS

    /** A phone that should run: due, trusted Wi-Fi, a decliner of KeepPaired, nothing in the way. */
    private fun base(trigger: Trigger = Trigger.ALARM) = Inputs(
        modeActive = true, trigger = trigger, limitMs = 7 * day, keepPaired = KeepPairedAnswer.KEEP_LIMIT, stayPairedWritten = false,
        pairingLost = false, read = PairingRead.Found(now - 6 * day - 2 * PairingRefreshPolicy.HOUR_MS), ineffectiveHops = 0,
        lastKeyAuthWall = null, nowWall = now, lastTryWall = 0L, callBusy = false, gateRefuses = false, wifiConnected = true,
        networkTrusted = true, blocked = false, wdOnNotOurs = false, wdUnknownNotOurs = false,
    )

    private fun v(i: Inputs) = PairingRefreshPolicy.decide(i).verdict

    @Test fun aDueDeclinerOnTrustedWifiRuns() = assertEquals(Verdict.RUN, v(base()))
    @Test fun anotherModeIsNotOurs() = assertEquals(Verdict.NOT_THIS_MODE, v(base().copy(modeActive = false)))

    @Test
    fun aLimitOfZeroWeWroteIsLimitOff() = assertEquals(Verdict.LIMIT_OFF, v(base().copy(limitMs = 0L, keepPaired = KeepPairedAnswer.STAY_PAIRED, stayPairedWritten = true)))

    @Test
    fun aLimitOfZeroWeDidNotWriteIsTreatedAsSevenDaysAndGoesOn() {
        val d = PairingRefreshPolicy.decide(base().copy(limitMs = 0L))
        assertEquals(Verdict.RUN, d.verdict)
        assertTrue(d.limitAssumed)
    }

    @Test
    fun anUnreadableLimitIsAssumedSevenDaysAndGoesOn() {
        val d = PairingRefreshPolicy.decide(base().copy(limitMs = null))
        assertEquals(Verdict.RUN, d.verdict)
        assertTrue(d.limitAssumed)
    }

    @Test
    fun anAssumedLimitIsJudgedAtSevenDays() {
        val fresh = base().copy(limitMs = 0L, read = PairingRead.Found(now - day))
        assertEquals(Verdict.NOT_DUE, v(fresh))
    }

    @Test fun aLimitUnderADayIsTooShort() = assertEquals(Verdict.LIMIT_TOO_SHORT, v(base().copy(limitMs = day - 1)))

    @Test
    fun aUserWhoWasNeverAskedIsAskedFirstAndGetsNoHop() = assertEquals(Verdict.KEEP_PAIRED_FIRST, v(base().copy(keepPaired = KeepPairedAnswer.NOT_ASKED)))

    @Test
    fun aRefusedWriteAndAChangedLimitCountAsDecliners() {
        assertEquals(Verdict.RUN, v(base().copy(keepPaired = KeepPairedAnswer.WRITE_REFUSED)))
        // they said yes, but the limit now reads 7 days (changed elsewhere): the reading wins
        assertEquals(Verdict.RUN, v(base().copy(keepPaired = KeepPairedAnswer.STAY_PAIRED, stayPairedWritten = true)))
    }

    @Test
    fun aLostPairingOrAMissingEntryIsAlreadyLost() {
        assertEquals(Verdict.ALREADY_LOST, v(base().copy(pairingLost = true)))
        assertEquals(Verdict.ALREADY_LOST, v(base().copy(read = PairingRead.NoEntry)))
    }

    @Test
    fun twoIneffectiveHopsStopTheFeature() {
        assertEquals(Verdict.RUN, v(base().copy(ineffectiveHops = 1)))
        assertEquals(Verdict.HOP_INEFFECTIVE, v(base().copy(ineffectiveHops = 2)))
    }

    @Test
    fun notDueUntilAboutADayBeforeTheLimit() {
        assertEquals(Verdict.NOT_DUE, v(base().copy(read = PairingRead.Found(now - 5 * day))))
        assertEquals(Verdict.RUN, v(base().copy(read = PairingRead.Found(now - 6 * day - 1))))
    }

    @Test
    fun tooCloseToTheEndWhenTenMinutesRemain() =
        assertEquals(Verdict.TOO_CLOSE, v(base().copy(read = PairingRead.Found(now - 7 * day + 5 * 60_000L))))

    @Test
    fun ourStampIsUsedWhenTheReadIsUnreadableAndAbsentMeansDue() {
        val unreadable = base().copy(read = PairingRead.Unreadable(PairingRead.Why.TIMED_OUT))
        assertEquals(Verdict.RUN, v(unreadable))
        // A call's read that could not read falls back to our stamp; the alarm judges after it connects (round 2 H1), so it goes on.
        assertEquals(Verdict.NOT_DUE, v(unreadable.copy(lastKeyAuthWall = now - day, trigger = Trigger.CALL_END)))
        assertEquals(Verdict.RUN, v(unreadable.copy(lastKeyAuthWall = now - day, trigger = Trigger.ALARM)))
        assertEquals(Verdict.RUN, v(base().copy(read = null, lastKeyAuthWall = null, trigger = Trigger.ALARM)))
        assertEquals("round 3: a call with no clock and no readable time is DUE, never a stop", Verdict.RUN, v(unreadable.copy(trigger = Trigger.CALL_END)))
    }

    @Test
    fun theReadingBeatsOurStamp() = assertEquals(Verdict.NOT_DUE, v(base().copy(lastKeyAuthWall = now - 8 * day, read = PairingRead.Found(now - day))))

    @Test
    fun aTryWithinTheHourBacksOff() = assertEquals(Verdict.BACKING_OFF, v(base().copy(lastTryWall = now - 59 * 60_000L)))

    @Test fun aCallInTheWayIsCall() = assertEquals(Verdict.CALL, v(base().copy(callBusy = true)))

    @Test
    fun theEnableGateOnlyMattersForTheAlarmTrigger() {
        assertEquals(Verdict.GATE, v(base(Trigger.ALARM).copy(gateRefuses = true)))
        assertEquals(Verdict.RUN, v(base(Trigger.CALL_END).copy(gateRefuses = true)))
    }

    @Test
    fun everyTriggerNeedsTrustedWifi() {
        for (t in Trigger.values()) {
            assertEquals(Verdict.NETWORK, v(base(t).copy(wifiConnected = false)))
            assertEquals(Verdict.NETWORK, v(base(t).copy(networkTrusted = false)))
        }
    }

    @Test fun autoBlockerBlocks() = assertEquals(Verdict.BLOCKED, v(base().copy(blocked = true)))
    @Test fun aUsersOwnWirelessDebuggingIsNotOurs() = assertEquals(Verdict.NOT_OUR_ON, v(base().copy(wdOnNotOurs = true)))

    @Test
    fun aHiddenSwitchBlocksOnlyTheAlarmTrigger() {
        assertEquals(Verdict.HIDDEN, v(base(Trigger.ALARM).copy(wdUnknownNotOurs = true)))
        assertEquals(Verdict.RUN, v(base(Trigger.CALL_END).copy(wdUnknownNotOurs = true)))
    }

    @Test
    fun firstMatchWins() {
        val everythingWrong = base().copy(modeActive = false, callBusy = true, blocked = true, wifiConnected = false)
        assertEquals(Verdict.NOT_THIS_MODE, v(everythingWrong))
        assertFalse(v(base().copy(keepPaired = KeepPairedAnswer.NOT_ASKED, callBusy = true)) == Verdict.CALL)
    }

    // ---- BabApps #496 (own find in the blast-radius walk): off-Wi-Fi recording's listener is the user's, and its loopback connects keep the clock ----

    @Test
    fun offWifiRecordingOnMeansNoHopBecauseItsLoopbackConnectsAlreadyKeepTheClockAndItsListenerIsTheUsers() =
        assertEquals(Verdict.OFFLINE_RECORDING, v(base().copy(offlineRecordingOn = true)))

    @Test
    fun theOfflineRowComesAfterTheModeRow() =
        assertEquals(Verdict.NOT_THIS_MODE, v(base().copy(modeActive = false, offlineRecordingOn = true)))
}
