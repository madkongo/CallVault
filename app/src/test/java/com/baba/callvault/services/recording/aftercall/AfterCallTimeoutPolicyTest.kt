/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy.HeldFacts
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy.OnOpen
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy.UnansweredAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chosen timeout, its clock rules and the on-open decision (BabApps #468 / #548). Pure: no Android. */
class AfterCallTimeoutPolicyTest {

    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun facts(
        shownAt: Long = 0L, now: Long = 0L, asked: Long = 0L, since: Long = 0L, hwm: Long = 0L, delay: Long = day,
        sameBoot: Boolean = false, shownElapsed: Long = 0L, nowElapsed: Long = 0L, engaged: Boolean = false, frozen: Boolean = false,
        deleteRequested: Boolean = false,
    ) = HeldFacts(
        stillPending = true, inCatalog = true, deleteRequested = deleteRequested, engaged = engaged, shownAtMs = shownAt, nowMs = now, frozen = frozen,
        delayMs = delay, askedAtMs = asked, sinceMs = since, shownHwmMs = hwm, shownElapsedMs = shownElapsed, shownSameBoot = sameBoot, nowElapsedMs = nowElapsed,
    )

    @Test
    fun `hours outside the five choices read as 24 so a bad import never shortens a delete`() {
        assertEquals(listOf(1, 6, 24, 72, 168), AfterCallPolicy.DELAY_HOURS)
        listOf(0, -5, 2, 25, 169, Int.MAX_VALUE).forEach { assertEquals(24, AfterCallPolicy.delayHoursOf(it)) }
        AfterCallPolicy.DELAY_HOURS.forEach { assertEquals(it, AfterCallPolicy.delayHoursOf(it)) }
    }

    @Test
    fun `keep asking with backup off reads as keep after 7 days, with backup on it stays`() {
        val off = AfterCallPolicy.effectiveChoice(AfterCallUnanswered.WAIT, 1, backupOn = false)
        assertEquals(AfterCallUnanswered.KEEP, off.choice)
        assertEquals(168, off.hours)
        assertEquals(AfterCallUnanswered.WAIT, AfterCallPolicy.effectiveChoice(AfterCallUnanswered.WAIT, 1, backupOn = true).choice)
        assertEquals(6, AfterCallPolicy.effectiveChoice(AfterCallUnanswered.DELETE_AFTER_24H, 6, backupOn = false).hours)
    }

    @Test
    fun `a first showing is trusted only when set, not before the ask, not in the future and not behind the clock mark`() {
        assertTrue(AfterCallPolicy.validShownAt(shownAtMs = 5_000, askedAtMs = 4_000, shownHwmMs = 5_000, nowMs = 9_000))
        assertFalse("never shown", AfterCallPolicy.validShownAt(0, 4_000, 0, 9_000))
        assertFalse("shown before it was asked", AfterCallPolicy.validShownAt(3_000, 4_000, 0, 9_000))
        assertFalse("in the future", AfterCallPolicy.validShownAt(10_000, 4_000, 0, 9_000))
        assertFalse("stamped by a clock behind the mark (a phone that booted with a past date)", AfterCallPolicy.validShownAt(5_000, 4_000, 8_000, 9_000))
    }

    @Test
    fun `delete waits for the chosen period counted from the first showing, then deletes`() {
        val shown = 10 * day
        val base = facts(shownAt = shown, asked = shown - hour, delay = 6 * hour)
        assertEquals(UnansweredAction.DEFER, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, base.copy(nowMs = shown + 6 * hour - 1)))
        assertEquals(UnansweredAction.DELETE, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, base.copy(nowMs = shown + 6 * hour)))
    }

    @Test
    fun `a stricter change counts from since, so calls already waiting get the full new period`() {
        val shown = 10 * day
        val f = facts(shownAt = shown, asked = shown, delay = hour, since = shown + 5 * hour, now = shown + 5 * hour + 30 * 60_000L)
        assertEquals("shown long ago but the new period only began at since", UnansweredAction.DEFER, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f))
        assertEquals(UnansweredAction.DELETE, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f.copy(nowMs = shown + 6 * hour)))
    }

    @Test
    fun `in the boot it was shown, the monotonic clock decides and a jumped wall clock cannot delete early`() {
        val shown = 10 * day
        val f = facts(shownAt = shown, asked = shown, delay = day, sameBoot = true, shownElapsed = 1_000, nowElapsed = 1_000 + hour, now = shown + 3 * day)
        assertEquals(UnansweredAction.DEFER, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f.copy(nowMs = shown + day + 1)))
        assertEquals(UnansweredAction.DELETE, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f.copy(nowElapsedMs = 1_000 + day, nowMs = shown + day)))
    }

    @Test
    fun `an untrusted showing keeps the call and never deletes it (C104, M4)`() {
        val f = facts(shownAt = 5 * day, asked = 6 * day, now = 40 * day, delay = hour)
        assertEquals("shown before it was asked", UnansweredAction.KEEP, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f))
        assertEquals(UnansweredAction.KEEP, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f.copy(shownAtMs = 0L)))
        assertEquals("behind the mark", UnansweredAction.KEEP, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, f.copy(shownAtMs = 7 * day, askedAtMs = 6 * day, shownHwmMs = 9 * day)))
    }

    @Test
    fun `keep counts from the ask and a check that runs early looks again later`() {
        val f = facts(asked = 10 * day, delay = 3 * 24 * hour)
        assertEquals(UnansweredAction.DEFER, AfterCallPolicy.unansweredAction(AfterCallUnanswered.KEEP, f.copy(nowMs = 10 * day + day)))
        assertEquals(UnansweredAction.KEEP, AfterCallPolicy.unansweredAction(AfterCallUnanswered.KEEP, f.copy(nowMs = 10 * day + 3 * day)))
        assertEquals("an ask in the future reads as now", UnansweredAction.DEFER, AfterCallPolicy.unansweredAction(AfterCallUnanswered.KEEP, f.copy(askedAtMs = 99 * day, nowMs = 10 * day)))
    }

    @Test
    fun `keep asking never decides, and a tapped delete, frozen and engaged still win`() {
        assertEquals(UnansweredAction.NOTHING, AfterCallPolicy.unansweredAction(AfterCallUnanswered.WAIT, facts(shownAt = 1, asked = 1, now = 900 * day)))
        assertEquals(UnansweredAction.DELETE, AfterCallPolicy.unansweredAction(AfterCallUnanswered.WAIT, facts(deleteRequested = true)))
        assertEquals(UnansweredAction.NOTHING, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, facts(shownAt = 1, asked = 1, now = 900 * day, frozen = true)))
        assertEquals(UnansweredAction.KEEP, AfterCallPolicy.unansweredAction(AfterCallUnanswered.DELETE_AFTER_24H, facts(shownAt = 1, asked = 1, now = 900 * day, engaged = true)))
    }

    @Test
    fun `the next look is never sooner than a minute`() {
        val f = facts(shownAt = 100, asked = 100, now = 100 + day - 5, delay = day)
        assertEquals(60_000L, AfterCallPolicy.waitLeftMs(AfterCallUnanswered.DELETE_AFTER_24H, f))
    }

    @Test
    fun `the list on open needs all nine conditions, and says which failed first`() {
        fun d(
            askOnOpen: Boolean = true, ask: Boolean = true, wizard: Boolean = true, keyguard: Boolean = false, call: Boolean = false,
            overlay: Boolean = false, waiting: Int = 2, destination: Boolean = false, snoozed: Boolean = false,
        ) = AfterCallPolicy.shouldShowWaitingOnOpen(
            askOnOpen = askOnOpen, modeIsAsk = ask, wizardDone = wizard, keyguardLocked = keyguard, callInProgress = call,
            overlayShowing = overlay, waitingCount = waiting, launchHasDestination = destination, snoozed = snoozed,
        )
        assertEquals(OnOpen.SHOW, d())
        assertEquals(OnOpen.OFF, d(askOnOpen = false))
        assertEquals(OnOpen.OFF, d(ask = false))
        assertEquals(OnOpen.WIZARD, d(wizard = false))
        assertEquals(OnOpen.KEYGUARD, d(keyguard = true))
        assertEquals(OnOpen.CALL, d(call = true))
        assertEquals(OnOpen.OVERLAY, d(overlay = true))
        assertEquals(OnOpen.NONE, d(waiting = 0))
        assertEquals(OnOpen.DESTINATION, d(destination = true))
        assertEquals("Later with a time: not before it", OnOpen.SNOOZED, d(snoozed = true))
        assertEquals("the setting off still wins", OnOpen.OFF, d(askOnOpen = false, snoozed = true))
        // A snoozed entry is used up, not kept for the unlock: the screen must not pop up a moment later.
        assertEquals(OnOpen.SNOOZED, d(snoozed = true, keyguard = true))
    }
}
