/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #497 (design E2 §2): the [Turn off USB debugging] button's rules, the restorer in the mode, and the one place a USB off is reacted to. */
class UsbTurnOffTest {

    private fun offer(
        usb: UsbDebuggingState = UsbDebuggingState.ON,
        ours: Boolean = true,
        offline: Boolean = false,
        builtIn: Boolean = true,
    ) = UsbTurnOffOffer.decide(usb = usb, ours = ours, offlineRecordingOn = offline, builtIn = builtIn)

    @Test fun provenOnAndOursOffersTheButton() = assertEquals(UsbTurnOffOffer.OFFER, offer())

    @Test
    fun onlyAProvenOnIsEverOffered() {
        assertEquals(UsbTurnOffOffer.NONE, offer(usb = UsbDebuggingState.OFF))
        assertEquals(UsbTurnOffOffer.NONE, offer(usb = UsbDebuggingState.UNKNOWN))
    }

    @Test
    fun aSwitchTheUserSetIsExplainedNotOffered() = assertEquals(UsbTurnOffOffer.EXPLAIN_NOT_OURS, offer(ours = false))

    @Test
    fun offWifiRecordingNeedsItsListenerClosedFirstSoTheButtonWaits() = assertEquals(UsbTurnOffOffer.WAIT_FOR_OFFLINE_OFF, offer(offline = true))

    @Test fun shizukuModeNeverOffers() = assertEquals(UsbTurnOffOffer.NONE, offer(builtIn = false))

    // ---- the run: confirm, guard, write; each refusal is said and never a silent success ----

    private class Run(
        var guard: UsbDebuggingOff = UsbDebuggingOff.PROCEED,
        var written: Boolean = true,
        var ambiguous: Boolean = false,
        var refusedForCall: Boolean = false,
    ) {
        val calls = mutableListOf<String>()
        fun go(): UsbTurnOff.Result = UsbTurnOff.run(
            guard = { calls += "guard"; guard },
            commitMode = { calls += "commit-mode" },
            write = { calls += "write"; UsbTurnOff.WriteAnswer(written, ambiguous, refusedForCall) },
            clearOwner = { calls += "clear-owner" },
        )
    }

    @Test
    fun theOrderIsCommitThenGuardThenWriteThenClear() {
        val r = Run()
        assertEquals(UsbTurnOff.Result.TURNED_OFF, r.go())
        assertEquals(listOf("commit-mode", "guard", "write", "clear-owner"), r.calls)
    }

    @Test
    fun aGuardThatWarnsStopsBeforeTheWrite() {
        for (g in listOf(UsbDebuggingOff.WARN_LOSES_OFFLINE, UsbDebuggingOff.WARN_NO_WAY_IN)) {
            val r = Run(guard = g)
            assertEquals(UsbTurnOff.Result.GUARD_REFUSED, r.go())
            assertFalse(r.calls.contains("write"))
            assertFalse("the owner mark stays: nothing was turned off", r.calls.contains("clear-owner"))
        }
    }

    @Test
    fun aCallRefusesTheWriteAndKeepsTheMark() {
        val r = Run(written = false, refusedForCall = true)
        assertEquals(UsbTurnOff.Result.REFUSED_CALL, r.go())
        assertFalse(r.calls.contains("clear-owner"))
    }

    @Test
    fun anAmbiguousAnswerIsNeverReportedAsDone() {
        val r = Run(written = false, ambiguous = true)
        assertEquals(UsbTurnOff.Result.UNCONFIRMED, r.go())
        assertFalse(r.calls.contains("clear-owner"))
    }

    @Test
    fun aRefusedWriteIsFailedAndKeepsTheMark() {
        val r = Run(written = false)
        assertEquals(UsbTurnOff.Result.FAILED, r.go())
        assertFalse(r.calls.contains("clear-owner"))
    }

    // ---- the restorer and the other reactors in the mode ----

    @Test
    fun theRestorerNeverSwitchesItBackOnInTheMode() {
        for (screenOn in listOf(true, false)) for (locked in listOf(true, false)) {
            assertEquals(
                UsbRestore.NONE,
                UsbDebuggingRestorePolicy.decide(true, true, screenOn, locked, emptyList(), 0L, autoBlocked = false, duringCallsMode = true),
            )
        }
        assertEquals(UsbRestore.RESTORE, UsbDebuggingRestorePolicy.decide(true, true, false, true, emptyList(), 0L, autoBlocked = false, duringCallsMode = false))
    }

    @Test
    fun aUsbOffBetweenCallsInTheModeStartsNoRecoveryAndNoWindow() {
        val r = UsbOffReaction.decide(duringCallsMode = true, callUp = false)
        assertEquals(UsbOffReaction.Reaction.LEAVE_ALONE_IN_MODE, r)
    }

    @Test
    fun aUsbOffDuringACallInTheModeKeepsTheOrdinaryReaction() =
        assertEquals(UsbOffReaction.Reaction.ORDINARY, UsbOffReaction.decide(duringCallsMode = true, callUp = true))

    @Test
    fun anUnreadableCallStateKeepsTheOrdinaryReaction() =
        assertEquals(UsbOffReaction.Reaction.ORDINARY, UsbOffReaction.decide(duringCallsMode = true, callUp = null))

    @Test
    fun anotherModeKeepsTheOrdinaryReaction() {
        assertEquals(UsbOffReaction.Reaction.ORDINARY, UsbOffReaction.decide(duringCallsMode = false, callUp = false))
        assertTrue(true)
    }
}
