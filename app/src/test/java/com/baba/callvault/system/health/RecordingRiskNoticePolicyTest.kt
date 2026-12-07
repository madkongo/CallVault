package com.baba.callvault.system.health

import com.baba.callvault.system.health.RecordingRiskNoticePolicy.Decision
import com.baba.callvault.system.health.RecordingRiskNoticePolicy.State
import com.baba.callvault.system.health.RiskReason.APP_HIBERNATION
import com.baba.callvault.system.health.RiskReason.BACKGROUND_RESTRICTED
import com.baba.callvault.system.health.RiskReason.BATTERY_LIMITS
import com.baba.callvault.system.health.RiskReason.PHONE_PERMISSION_OFF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R5: when the background notice is posted, updated, cancelled or left alone. */
class RecordingRiskNoticePolicyTest {

    private val day = RecordingRiskNoticePolicy.DAY_MS
    private val now = 10 * day

    @Test
    fun `a first reason posts`() {
        val d = RecordingRiskNoticePolicy.decide(State(), now, listOf(BATTERY_LIMITS), unknown = emptySet(), recordingOff = false)
        assertEquals(Decision.Post(listOf(BATTERY_LIMITS), updating = false), d)
    }

    @Test
    fun `no reason cancels`() {
        val d = RecordingRiskNoticePolicy.decide(State(lastPostedSet = setOf(BATTERY_LIMITS)), now, emptyList(), unknown = emptySet(), recordingOff = false)
        assertTrue(d is Decision.Cancel)
    }

    @Test
    fun `recording switched off cancels even when reasons hold`() {
        val d = RecordingRiskNoticePolicy.decide(State(), now, listOf(BATTERY_LIMITS), unknown = emptySet(), recordingOff = true)
        assertTrue(d is Decision.Cancel)
    }

    @Test
    fun `the same reasons as last time are not posted again`() {
        val state = State(lastPostedAt = now - 5 * day, lastPostedSet = setOf(BATTERY_LIMITS, APP_HIBERNATION))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(APP_HIBERNATION, BATTERY_LIMITS), unknown = emptySet(), recordingOff = false)
        assertTrue(d is Decision.Skip)
    }

    @Test
    fun `a changed set a day later updates the notice in place`() {
        val state = State(lastPostedAt = now - day, lastPostedSet = setOf(BATTERY_LIMITS))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), unknown = emptySet(), recordingOff = false)
        assertEquals(Decision.Post(listOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), updating = true), d)
    }

    @Test
    fun `a changed set within a day of the last post waits`() {
        val state = State(lastPostedAt = now - day + 1, lastPostedSet = setOf(BATTERY_LIMITS))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BACKGROUND_RESTRICTED), unknown = emptySet(), recordingOff = false)
        assertTrue(d is Decision.Skip)
    }

    @Test
    fun `a clock that went backwards does not block a post for ever`() {
        val state = State(lastPostedAt = now + 3 * day, lastPostedSet = setOf(BATTERY_LIMITS))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(APP_HIBERNATION), unknown = emptySet(), recordingOff = false)
        assertTrue(d is Decision.Post)
    }

    @Test
    fun `a check is due once a day, at boot, and never twice in a row on the tick`() {
        assertTrue(RecordingRiskNoticePolicy.isCheckDue(State(), now, atBoot = false))
        val checked = State(lastCheckAt = now - 1000)
        assertFalse(RecordingRiskNoticePolicy.isCheckDue(checked, now, atBoot = false))
        assertTrue(RecordingRiskNoticePolicy.isCheckDue(checked, now, atBoot = true))
        assertTrue(RecordingRiskNoticePolicy.isCheckDue(State(lastCheckAt = now - day), now, atBoot = false))
        assertTrue(RecordingRiskNoticePolicy.isCheckDue(State(lastCheckAt = now + day), now, atBoot = false))
    }

    @Test
    fun `state after a post remembers the set and the time`() {
        val after = RecordingRiskNoticePolicy.nextState(State(), Decision.Post(listOf(BATTERY_LIMITS), false), now)
        assertEquals(State(lastCheckAt = now, lastPostedAt = now, lastPostedSet = setOf(BATTERY_LIMITS)), after)
    }

    @Test
    fun `state after a cancel forgets the set so a return posts again`() {
        val before = State(lastCheckAt = 1, lastPostedAt = 5, lastPostedSet = setOf(BATTERY_LIMITS))
        val after = RecordingRiskNoticePolicy.nextState(before, Decision.Cancel("x"), now)
        assertEquals(State(lastCheckAt = now, lastPostedAt = 5, lastPostedSet = emptySet()), after)
    }

    @Test
    fun `state after a skip only records the check`() {
        val before = State(lastCheckAt = 1, lastPostedAt = 5, lastPostedSet = setOf(BATTERY_LIMITS))
        assertEquals(before.copy(lastCheckAt = now), RecordingRiskNoticePolicy.nextState(before, Decision.Skip("x"), now))
    }

    @Test
    fun `state round-trips through its stored form, and junk is ignored`() {
        val state = State(3, 4, setOf(APP_HIBERNATION, BATTERY_LIMITS))
        assertEquals(state.lastPostedSet, RecordingRiskNoticePolicy.parseSet(RecordingRiskNoticePolicy.formatSet(state.lastPostedSet)))
        assertEquals(setOf(BATTERY_LIMITS), RecordingRiskNoticePolicy.parseSet("BATTERY_LIMITS,NOPE,"))
        assertEquals(emptySet<RiskReason>(), RecordingRiskNoticePolicy.parseSet(null))
    }

    @Test
    fun `one reason is the text, several are a bullet list`() {
        assertEquals("Battery limits are on", RecordingRiskNoticePolicy.noticeText(listOf("Battery limits are on")))
        assertEquals("• A\n• B", RecordingRiskNoticePolicy.noticeText(listOf("A", "B")))
        assertEquals("• A\n• B\n• C", RecordingRiskNoticePolicy.noticeText(listOf("A", "B", "C")))
    }

    // --- G12-A3 (BabApps #442): an unreadable reason keeps the notice, on every trigger -------------------------------

    private val posted = State(lastCheckAt = 7, lastPostedAt = now - 5 * day, lastPostedSet = setOf(BATTERY_LIMITS))

    @Test
    fun `an unreadable posted reason never cancels and does not move the check`() {
        val d = RecordingRiskNoticePolicy.decide(posted, now, emptyList(), unknown = setOf(BATTERY_LIMITS), recordingOff = false)
        assertEquals(Decision.Skip("readings unknown; notice kept", moveCheck = false), d)
        assertEquals(posted, RecordingRiskNoticePolicy.nextState(posted, d, now))
    }

    @Test
    fun `nothing posted and everything unreadable skips without moving the check`() {
        val d = RecordingRiskNoticePolicy.decide(State(lastCheckAt = 7), now, emptyList(), unknown = setOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), recordingOff = false)
        assertEquals(Decision.Skip("readings unknown", moveCheck = false), d)
        assertEquals(State(lastCheckAt = 7), RecordingRiskNoticePolicy.nextState(State(lastCheckAt = 7), d, now))
    }

    @Test
    fun `a posted reason that reads false while another is unreadable and was never posted cancels`() {
        val d = RecordingRiskNoticePolicy.decide(posted, now, emptyList(), unknown = setOf(BACKGROUND_RESTRICTED), recordingOff = false)
        assertTrue(d.toString(), d is Decision.Cancel)
    }

    @Test
    fun `a posted reason unreadable beside a new holding one is kept in the set that is posted`() {
        val state = posted.copy(lastPostedAt = now - 2 * day)
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BACKGROUND_RESTRICTED), unknown = setOf(BATTERY_LIMITS), recordingOff = false)
        assertEquals(Decision.Post(listOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), updating = true), d)
    }

    @Test
    fun `the same effective set as posted, one reason carried by an unknown, skips and does not move the check`() {
        val state = posted.copy(lastPostedSet = setOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BACKGROUND_RESTRICTED), unknown = setOf(BATTERY_LIMITS), recordingOff = false)
        assertEquals(Decision.Skip("same reasons as the notice already posted", moveCheck = false), d)
    }

    @Test
    fun `recording switched off still cancels when a reading is unknown`() {
        val d = RecordingRiskNoticePolicy.decide(posted, now, emptyList(), unknown = setOf(BATTERY_LIMITS), recordingOff = true)
        assertTrue(d is Decision.Cancel)
    }

    // --- round 2, review M1: a reason read as gone leaves the notice while an unreadable one stays -------------------

    @Test
    fun `a posted reason that now reads false leaves the notice while an unreadable one stays`() {
        val state = State(lastCheckAt = 7, lastPostedAt = now - 2 * day, lastPostedSet = setOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED))
        val d = RecordingRiskNoticePolicy.decide(state, now, emptyList(), unknown = setOf(BACKGROUND_RESTRICTED), recordingOff = false)
        assertEquals(Decision.Post(listOf(BACKGROUND_RESTRICTED), updating = true), d)
    }

    @Test
    fun `the same case within a day of the post waits, without moving the check`() {
        val state = State(lastCheckAt = 7, lastPostedAt = now - day + 1, lastPostedSet = setOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED))
        val d = RecordingRiskNoticePolicy.decide(state, now, emptyList(), unknown = setOf(BACKGROUND_RESTRICTED), recordingOff = false)
        assertEquals(Decision.Skip("a notice was posted less than a day ago", moveCheck = false), d)
    }
    // --- G08-A2 (BabApps #364, N2-020): the urgent reason is judged once per change (design W3-G08 section 2.3, T2) -------------

    private val phone = setOf(PHONE_PERMISSION_OFF)

    @Test
    fun `the urgent reason is the only one that is urgent, and it comes first`() {
        assertEquals(listOf(PHONE_PERMISSION_OFF), RiskReason.values().filter { it.urgent })
        assertEquals(PHONE_PERMISSION_OFF, RiskReason.values().first())
    }

    @Test
    fun `an urgent reason that is added posts now, however recently a notice was posted or checked`() {
        val state = State(lastCheckAt = now - 1000, lastPostedAt = now - 1000, lastPostedSet = setOf(BATTERY_LIMITS), lastJudgedUrgent = emptySet())
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(PHONE_PERMISSION_OFF, BATTERY_LIMITS), unknown = emptySet(), recordingOff = false)
        assertEquals(Decision.Post(listOf(PHONE_PERMISSION_OFF, BATTERY_LIMITS), updating = true), d)
    }

    @Test
    fun `a check is due when the urgent part changed, not when it is the same or unknown`() {
        val checked = State(lastCheckAt = now - 1000, lastJudgedUrgent = emptySet())
        assertTrue(RecordingRiskNoticePolicy.isCheckDue(checked, now, atBoot = false, urgentNow = phone))
        assertFalse(RecordingRiskNoticePolicy.isCheckDue(checked, now, atBoot = false, urgentNow = emptySet()))
        assertFalse(RecordingRiskNoticePolicy.isCheckDue(checked, now, atBoot = false, urgentNow = null))
        assertTrue(RecordingRiskNoticePolicy.isCheckDue(checked.copy(lastJudgedUrgent = phone), now, atBoot = false, urgentNow = emptySet()))
    }

    @Test
    fun `the urgent part is the urgent reasons that hold, empty when none, null when one is unreadable`() {
        assertEquals(phone, RecordingRiskNoticePolicy.urgentNow(listOf(PHONE_PERMISSION_OFF, BATTERY_LIMITS), emptySet(), recordingOff = false))
        assertEquals(emptySet<RiskReason>(), RecordingRiskNoticePolicy.urgentNow(listOf(BATTERY_LIMITS), emptySet(), recordingOff = false))
        assertEquals(null, RecordingRiskNoticePolicy.urgentNow(emptyList(), setOf(PHONE_PERMISSION_OFF), recordingOff = false))
        assertEquals(emptySet<RiskReason>(), RecordingRiskNoticePolicy.urgentNow(listOf(PHONE_PERMISSION_OFF), emptySet(), recordingOff = true))
    }

    @Test
    fun `every decision records what it judged, so the same reading is not due again`() {
        val before = State(lastCheckAt = 1, lastPostedAt = 5, lastPostedSet = setOf(BATTERY_LIMITS))
        val post = RecordingRiskNoticePolicy.nextState(before, Decision.Post(listOf(PHONE_PERMISSION_OFF), false), now, urgentNow = phone)
        assertEquals(phone, post.lastJudgedUrgent)
        val cancel = RecordingRiskNoticePolicy.nextState(post, Decision.Cancel("x"), now, urgentNow = emptySet())
        assertEquals(emptySet<RiskReason>(), cancel.lastJudgedUrgent)
        val skip = RecordingRiskNoticePolicy.nextState(before, Decision.Skip("not shown"), now, urgentNow = phone)
        assertEquals(phone, skip.lastJudgedUrgent)
        assertFalse(RecordingRiskNoticePolicy.isCheckDue(skip, now + 60_000, atBoot = false, urgentNow = phone))
    }

    @Test
    fun `an unreadable urgent part leaves what was last judged`() {
        val before = State(lastCheckAt = 1, lastJudgedUrgent = phone)
        assertEquals(phone, RecordingRiskNoticePolicy.nextState(before, Decision.Skip("readings unknown", moveCheck = false), now, urgentNow = null).lastJudgedUrgent)
    }

    @Test
    fun `an urgent reason that went away while the notice shows updates it in place`() {
        val state = State(lastCheckAt = 7, lastPostedAt = now - 1000, lastPostedSet = setOf(PHONE_PERMISSION_OFF, BATTERY_LIMITS), lastJudgedUrgent = phone)
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BATTERY_LIMITS), unknown = emptySet(), recordingOff = false, noticeShowing = { true })
        assertEquals(Decision.Post(listOf(BATTERY_LIMITS), updating = true), d)
    }

    @Test
    fun `an urgent reason that went away with no notice showing adopts the set and posts nothing`() {
        val state = State(lastCheckAt = 7, lastPostedAt = now - 1000, lastPostedSet = setOf(PHONE_PERMISSION_OFF, BATTERY_LIMITS), lastJudgedUrgent = phone)
        for (showing in listOf(false, null)) {
            val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BATTERY_LIMITS), unknown = emptySet(), recordingOff = false, noticeShowing = { showing })
            assertTrue(d.toString(), d is Decision.Skip)
            val after = RecordingRiskNoticePolicy.nextState(state, d, now, urgentNow = emptySet())
            assertEquals(setOf(BATTERY_LIMITS), after.lastPostedSet)
            assertEquals(state.lastPostedAt, after.lastPostedAt)
            assertEquals(now, after.lastCheckAt)
        }
    }

    @Test
    fun `whether the notice is showing is read only when an urgent reason went away`() {
        var reads = 0
        val state = State(lastCheckAt = 7, lastPostedAt = now - 5 * day, lastPostedSet = setOf(BATTERY_LIMITS))
        RecordingRiskNoticePolicy.decide(state, now, listOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), unknown = emptySet(), recordingOff = false, noticeShowing = { reads++; true })
        assertEquals(0, reads)
    }

    @Test
    fun `an urgent reason that went away and left nothing cancels`() {
        val state = State(lastCheckAt = 7, lastPostedAt = now - 1000, lastPostedSet = phone, lastJudgedUrgent = phone)
        assertTrue(RecordingRiskNoticePolicy.decide(state, now, emptyList(), unknown = emptySet(), recordingOff = false, noticeShowing = { false }) is Decision.Cancel)
    }

    @Test
    fun `an urgent reason that is unreadable but was posted is carried and not re-judged`() {
        val state = State(lastCheckAt = 7, lastPostedAt = now - 1000, lastPostedSet = phone, lastJudgedUrgent = phone)
        val d = RecordingRiskNoticePolicy.decide(state, now, emptyList(), unknown = phone, recordingOff = false, noticeShowing = { false })
        assertEquals(Decision.Skip("readings unknown; notice kept", moveCheck = false), d)
    }

    @Test
    fun `the stored form of the judged set round-trips and an old store without it reads empty`() {
        assertEquals(phone, RecordingRiskNoticePolicy.parseSet(RecordingRiskNoticePolicy.formatSet(phone)))
        assertEquals(emptySet<RiskReason>(), State().lastJudgedUrgent)
    }

    // Row 158 (BabApps #528): a reason the card dropped leaves the notice at once, under the under-a-day rule too.
    @Test
    fun `a now-false reason leaves the notice at once while another reason is unreadable`() {
        val state = State(lastPostedAt = now - 1000, lastPostedSet = setOf(BATTERY_LIMITS, APP_HIBERNATION))
        val d = RecordingRiskNoticePolicy.decide(state, now, emptyList(), unknown = setOf(APP_HIBERNATION), recordingOff = false, noticeShowing = { true })
        assertEquals(Decision.Post(listOf(APP_HIBERNATION), updating = true, shrinkOnly = true), d)
    }

    @Test
    fun `a now-false reason is dropped at once when the others still hold`() {
        val state = State(lastPostedAt = now - 1000, lastPostedSet = setOf(BATTERY_LIMITS, APP_HIBERNATION))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(APP_HIBERNATION), unknown = emptySet(), recordingOff = false, noticeShowing = { true })
        assertEquals(Decision.Post(listOf(APP_HIBERNATION), updating = true, shrinkOnly = true), d)
    }

    @Test
    fun `a dropped reason with no notice on screen posts nothing`() {
        val state = State(lastPostedAt = now - 1000, lastPostedSet = setOf(BATTERY_LIMITS, APP_HIBERNATION))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(APP_HIBERNATION), unknown = emptySet(), recordingOff = false, noticeShowing = { false })
        assertTrue(d is Decision.Skip)
    }

    @Test
    fun `an unreadable showing state never posts a smaller set`() {
        val state = State(lastPostedAt = now - 1000, lastPostedSet = setOf(BATTERY_LIMITS, APP_HIBERNATION))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(APP_HIBERNATION), unknown = emptySet(), recordingOff = false, noticeShowing = { null })
        assertTrue(d is Decision.Skip)
    }

    @Test
    fun `a dropped reason does not let a new reason past the once-a-day gate`() {
        val state = State(lastPostedAt = now - 1000, lastPostedSet = setOf(BATTERY_LIMITS))
        val d = RecordingRiskNoticePolicy.decide(state, now, listOf(BACKGROUND_RESTRICTED), unknown = emptySet(), recordingOff = false, noticeShowing = { true })
        assertTrue(d is Decision.Skip)
    }

    @Test
    fun `a shrink does not restart the once-a-day wait for a reason that joins later`() {
        val first = State(lastCheckAt = now - 2 * day, lastPostedAt = now - day + 1000, lastPostedSet = setOf(BATTERY_LIMITS, APP_HIBERNATION))
        val shrink = RecordingRiskNoticePolicy.decide(first, now, listOf(APP_HIBERNATION), unknown = emptySet(), recordingOff = false, noticeShowing = { true })
        val after = RecordingRiskNoticePolicy.nextState(first, shrink, now)
        assertEquals(first.lastPostedAt, after.lastPostedAt)
        assertEquals(setOf(APP_HIBERNATION), after.lastPostedSet)

        // a day after the ORIGINAL post a new reason is told; the shrink did not push that out
        val later = now + 1001
        val d = RecordingRiskNoticePolicy.decide(after, later, listOf(APP_HIBERNATION, BACKGROUND_RESTRICTED), unknown = emptySet(), recordingOff = false)
        assertTrue(d is Decision.Post)
    }
}
