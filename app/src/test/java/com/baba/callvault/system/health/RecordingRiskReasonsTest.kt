package com.baba.callvault.system.health

import com.baba.callvault.system.health.RecordingRiskReasons.MicProblemRead.Known
import com.baba.callvault.system.health.RecordingRiskReasons.Reading
import com.baba.callvault.system.health.RiskReason.APP_HIBERNATION
import com.baba.callvault.system.health.RiskReason.BACKGROUND_RESTRICTED
import com.baba.callvault.system.health.RiskReason.BATTERY_LIMITS
import com.baba.callvault.system.health.RiskReason.NOTIFICATIONS_OFF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R5: which things can stop a call being recorded, in the order the card names them. */
class RecordingRiskReasonsTest {

    private val allHold = Reading(batteryLimited = true, backgroundRestricted = true, hibernation = true, notificationsOff = true)

    @Test
    fun `nothing holding gives no reasons`() {
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(Reading(false, false, false, false)))
    }

    @Test
    fun `every reason alone gives just that reason`() {
        assertEquals(listOf(BATTERY_LIMITS), RecordingRiskReasons.fromReading(Reading(true, false, false, false)))
        assertEquals(listOf(BACKGROUND_RESTRICTED), RecordingRiskReasons.fromReading(Reading(false, true, false, false)))
        // Parked by the owner 2026-11-21: the keep-alive already prevents the pause; counting it made almost every phone amber.
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(Reading(false, false, true, false)))
        assertEquals(listOf(NOTIFICATIONS_OFF), RecordingRiskReasons.fromReading(Reading(false, false, false, true)))
    }

    @Test
    fun `all four combinations come out in priority order`() {
        assertEquals(
            listOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED, NOTIFICATIONS_OFF),
            RecordingRiskReasons.fromReading(allHold),
        )
    }

    @Test
    fun `all sixteen combinations keep the priority order and match the flags`() {
        for (mask in 0..15) {
            val r = Reading(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0, mask and 8 != 0)
            val expected = listOfNotNull(
                BATTERY_LIMITS.takeIf { r.batteryLimited == true },
                BACKGROUND_RESTRICTED.takeIf { r.backgroundRestricted == true },
                NOTIFICATIONS_OFF.takeIf { r.notificationsOff == true },
            )
            assertEquals("mask $mask", expected, RecordingRiskReasons.fromReading(r))
        }
    }

    @Test
    fun `a read that failed is not a reason`() {
        val unreadable = Reading(null, null, null, null)
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(unreadable))
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(unreadable.copy(hibernation = true)))
    }

    @Test
    fun `the notice never lists notifications being off`() {
        val notice = RecordingRiskReasons.forNotice(RecordingRiskReasons.fromReading(allHold))
        assertEquals(listOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), notice)
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.forNotice(listOf(NOTIFICATIONS_OFF)))
    }

    @Test
    fun `the card shows risk when it would otherwise say ready`() {
        val reasons = listOf(BATTERY_LIMITS, APP_HIBERNATION)
        assertEquals(reasons, RecordingRiskReasons.forHero(statusIsReady = true, healthIsProblem = false, reasons = reasons))
    }

    @Test
    fun `risk never replaces a real error the card already shows`() {
        val reasons = listOf(BATTERY_LIMITS)
        assertTrue(RecordingRiskReasons.forHero(statusIsReady = false, healthIsProblem = false, reasons = reasons).isEmpty())
        assertTrue(RecordingRiskReasons.forHero(statusIsReady = true, healthIsProblem = true, reasons = reasons).isEmpty())
        assertTrue(RecordingRiskReasons.forHero(statusIsReady = false, healthIsProblem = true, reasons = reasons).isEmpty())
    }

    @Test
    fun `every reason has its own names for the card and the notice`() {
        // The two microphone reasons share one button, "Check again"; every other reason has its own fix.
        val own = RiskReason.values().filterNot { it == RiskReason.MIC_HELD_BY_OTHER || it == RiskReason.MIC_RESTART_FAILED || it == RiskReason.MIC_OWN_CAPTURE }
        assertEquals(own.size, own.map { it.fixTextRes }.toSet().size)
        assertEquals(RiskReason.values().size, RiskReason.values().map { it.lineTextRes }.toSet().size)
    }

    @Test
    fun `a stuck microphone problem adds its own card reason and never joins the background notice`() {
        val none = Reading(false, false, false, false)
        assertEquals(
            listOf(RiskReason.MIC_HELD_BY_OTHER),
            RecordingRiskReasons.fromReading(none.copy(micProblem = Known(com.baba.callvault.services.recording.MicHealProblem.Shown.HELD_BY_OTHER))),
        )
        val both = RecordingRiskReasons.fromReading(allHold.copy(micProblem = Known(com.baba.callvault.services.recording.MicHealProblem.Shown.RESTART_FAILED)))
        assertEquals(RiskReason.MIC_RESTART_FAILED, both.last())
        assertTrue(RecordingRiskReasons.forNotice(both).none { it == RiskReason.MIC_RESTART_FAILED })
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(none.copy(micProblem = Known(null))))
    }

    @Test
    fun `the apps own capture still running has its own card reason, not the other-holder one`() {
        val r = RecordingRiskReasons.fromReading(Reading(false, false, false, false, micProblem = Known(com.baba.callvault.services.recording.MicHealProblem.Shown.OWN_CAPTURE)))
        assertEquals(listOf(RiskReason.MIC_OWN_CAPTURE), r)
    }

    // --- G12-A3 -----------------------------------------------------------------------------------------------------

    @Test
    fun `the notice-eligible reasons whose read failed are the unknown ones`() {
        assertEquals(emptySet<RiskReason>(), RecordingRiskReasons.unknownForNotice(Reading(false, false, false, false)))
        assertEquals(setOf(BATTERY_LIMITS), RecordingRiskReasons.unknownForNotice(Reading(null, false, false, false)))
        assertEquals(setOf(BATTERY_LIMITS, BACKGROUND_RESTRICTED), RecordingRiskReasons.unknownForNotice(Reading(null, null, null, null)))
        // Notifications cannot be in a notice; hibernation is parked: neither is an unknown that keeps one.
        assertEquals(emptySet<RiskReason>(), RecordingRiskReasons.unknownForNotice(Reading(false, false, null, null)))
    }

    @Test
    fun `an unreadable microphone problem is not the same as none`() {
        val none = Reading(false, false, false, false, micProblem = Known(null))
        val unreadable = none.copy(micProblem = RecordingRiskReasons.MicProblemRead.Unreadable)
        assertEquals(false, RecordingRiskReasons.micUnreadable(none))
        assertEquals(true, RecordingRiskReasons.micUnreadable(unreadable))
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(unreadable))
    }

    @Test
    fun `the card shows a posted reason that cannot be re-checked, and never one that was not posted`() {
        val reading = Reading(batteryLimited = null, backgroundRestricted = null, hibernation = false, notificationsOff = true)
        val card = RecordingRiskReasons.forCard(reading, posted = setOf(BATTERY_LIMITS))
        assertEquals(listOf(BATTERY_LIMITS, NOTIFICATIONS_OFF), card.reasons)
        assertEquals(setOf(BATTERY_LIMITS), card.unchecked)
        assertEquals(emptySet<RiskReason>(), RecordingRiskReasons.forCard(reading, posted = emptySet()).unchecked)
    }

    // --- G08-A2 (BabApps #364): the Phone permission as a reason, and the RESTRICTED bucket -----------------------------

    @Test
    fun `a lost phone permission is the first reason and is eligible for the notice`() {
        val r = Reading(true, true, false, true, phonePermissionOff = true)
        assertEquals(RiskReason.PHONE_PERMISSION_OFF, RecordingRiskReasons.fromReading(r).first())
        assertTrue(RecordingRiskReasons.forNotice(RecordingRiskReasons.fromReading(r)).first() == RiskReason.PHONE_PERMISSION_OFF)
    }

    @Test
    fun `a reading that does not know the phone field does not hold it`() {
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(Reading(false, false, false, false)))
    }

    @Test
    fun `an unreadable phone permission is unknown for the notice`() {
        val r = Reading(false, false, false, false, phonePermissionOff = null)
        assertEquals(setOf(RiskReason.PHONE_PERMISSION_OFF), RecordingRiskReasons.unknownForNotice(r))
        assertEquals(emptyList<RiskReason>(), RecordingRiskReasons.fromReading(r))
    }

    @Test
    fun `restricted is true if either read says so, false only when both read false, otherwise unknown`() {
        val f = RecordingRiskReasons::restrictedFrom
        assertEquals(true, f(true, false))
        assertEquals(true, f(false, true))
        assertEquals(true, f(null, true))
        assertEquals(true, f(true, null))
        assertEquals(false, f(false, false))
        assertEquals(null, f(false, null))
        assertEquals(null, f(null, false))
        assertEquals(null, f(null, null))
    }

    @Test
    fun `the restricted standby bucket is told from the other buckets`() {
        assertEquals(true, RecordingRiskReasons.isRestrictedBucket(android.app.usage.UsageStatsManager.STANDBY_BUCKET_RESTRICTED))
        assertEquals(false, RecordingRiskReasons.isRestrictedBucket(android.app.usage.UsageStatsManager.STANDBY_BUCKET_RARE))
        assertEquals(false, RecordingRiskReasons.isRestrictedBucket(android.app.usage.UsageStatsManager.STANDBY_BUCKET_ACTIVE))
        // NEVER (50) is "not started by the user yet", not Restricted (PhoneProfile).
        assertEquals(false, RecordingRiskReasons.isRestrictedBucket(50))
    }
}
