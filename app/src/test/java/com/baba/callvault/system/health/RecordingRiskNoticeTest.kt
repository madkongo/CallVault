package com.baba.callvault.system.health

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** R5: the one combined notice, posted, updated in place and cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingRiskNoticeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val day = RecordingRiskNoticePolicy.DAY_MS

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("cv_risk_notice", 0).edit().clear().apply()
    }

    private fun holding(vararg held: RiskReason) = RecordingRiskReasons.Reading(
        batteryLimited = RiskReason.BATTERY_LIMITS in held,
        backgroundRestricted = RiskReason.BACKGROUND_RESTRICTED in held,
        hibernation = false,
        notificationsOff = RiskReason.NOTIFICATIONS_OFF in held,
    )

    private fun shown() = shadowOf(manager).allNotifications

    @Test
    fun `a reason posts one notice with the fix action`() {
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, now = 10 * day, reading = holding(RiskReason.BATTERY_LIMITS))

        val n = shown().single()
        assertTrue(outcome.startsWith("posted"))
        assertEquals("Calls may not be recorded", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Battery limits are on", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Fix", n.actions.single().title.toString())
        assertNotNull(n.contentIntent)
    }

    @Test
    fun `a changed set a day later replaces the same notice with a list`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding(RiskReason.BATTERY_LIMITS))
        val outcome = RecordingRiskNotice.evaluate(
            app, RecordingRiskNotice.Trigger.TICK, 11 * day, holding(RiskReason.BATTERY_LIMITS, RiskReason.BACKGROUND_RESTRICTED),
        )

        val n = shown().single()
        assertTrue(outcome.startsWith("updated"))
        val text = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertEquals("• Battery limits are on\n• Android set CallVault to \"Restricted\"", text)
    }

    @Test
    fun `the same reasons again are left alone`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding(RiskReason.BATTERY_LIMITS))
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 20 * day, holding(RiskReason.BATTERY_LIMITS))

        assertTrue(outcome.startsWith("skipped"))
        assertEquals(1, shown().size)
    }

    @Test
    fun `no reason cancels it, and a return posts again`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding(RiskReason.BATTERY_LIMITS))
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 20 * day, holding())
        assertTrue(outcome.startsWith("cancelled"))
        assertTrue(shown().isEmpty())

        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 40 * day, holding(RiskReason.BATTERY_LIMITS))
        assertEquals(1, shown().size)
    }

    @Test
    fun `notifications being off alone posts nothing`() {
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding(RiskReason.NOTIFICATIONS_OFF))
        assertTrue(outcome.startsWith("cancelled"))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `the tick does nothing between daily checks`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding())
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, holding(RiskReason.BATTERY_LIMITS))
        assertTrue(outcome.startsWith("not due"))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `without the notification permission nothing is shown and it is tried again later`() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding(RiskReason.BATTERY_LIMITS))
        assertTrue(outcome, outcome.startsWith("skipped"))

        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day + 1000, holding(RiskReason.BATTERY_LIMITS))
        assertEquals(1, shown().size)
    }

    @Test
    fun `its id is not the keep-alive's and not another notice's`() {
        assertTrue(SilentFailureNotifier.ALL_IDS.contains(4734))
        assertTrue(!SilentFailureNotifier.ALL_IDS.contains(4720))
    }

    // --- G08-A2 (BabApps #364, N2-020): the backup alarm's check and the urgent reason ---------------------------------------

    private fun phoneOff(phoneOff: Boolean?, vararg held: RiskReason) = holding(*held).copy(phonePermissionOff = phoneOff)

    private fun lastLine(): String = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(app).orEmpty().lines().last { it.contains("risk notice (") }

    @Test
    fun `the backup trigger is gated like the tick, once a day`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding())
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BACKUP, 10 * day + 60_000, holding(RiskReason.BATTERY_LIMITS))
        assertTrue(outcome, outcome.startsWith("not due"))
        assertTrue(shown().isEmpty())

        val later = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BACKUP, 11 * day + 1, holding(RiskReason.BATTERY_LIMITS))
        assertTrue(later, later.startsWith("posted"))
        assertEquals(1, shown().size)
    }

    @Test
    fun `a backup line says backup`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BACKUP, 10 * day, holding(RiskReason.BATTERY_LIMITS))
        assertTrue(lastLine(), lastLine().contains("risk notice (backup): posted"))
    }

    @Test
    fun `a lost phone permission posts now, even a minute after the last check`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(false))
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(true))
        assertTrue(outcome, outcome.startsWith("posted"))
        val n = shown().single()
        assertEquals("Phone calls aren\u2019t being recorded", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun `the same lost permission is judged once, not on every tick`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        val again = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(true))
        assertTrue(again, again.startsWith("not due"))
        assertEquals(1, shown().size)
    }

    @Test
    fun `a swiped urgent notice is not posted again for the same reading`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        manager.cancelAll()
        val again = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BACKUP, 10 * day + 2 * 60_000, phoneOff(true))
        assertTrue(again, again.startsWith("not due"))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `a notice that could not be shown is not tried again every minute`() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val first = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        assertTrue(first, first.startsWith("skipped"))
        val next = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(true))
        assertTrue(next, next.startsWith("not due"))
    }

    @Test
    fun `a returned permission takes the notice down`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(false))
        assertTrue(outcome, outcome.startsWith("cancelled"))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `a returned permission beside another reason updates the notice in place when it is showing`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true, RiskReason.BATTERY_LIMITS))
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(false, RiskReason.BATTERY_LIMITS))
        assertTrue(outcome, outcome.startsWith("updated"))
        assertEquals("Battery limits are on", shown().single().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun `a returned permission beside another reason posts nothing when the notice was swiped`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true, RiskReason.BATTERY_LIMITS))
        manager.cancelAll()
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(false, RiskReason.BATTERY_LIMITS))
        assertTrue(outcome, outcome.startsWith("skipped"))
        assertTrue(shown().isEmpty())
        assertEquals(setOf(RiskReason.BATTERY_LIMITS), RecordingRiskNotice.postedSet(app))
    }

    @Test
    fun `an unreadable phone permission at boot posts nothing`() {
        // Restored from before the round-1 rewrite: an unreadable answer alone is never told as a loss.
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(null))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `an unreadable phone permission posts nothing and does not make the check due again`() {
        // Judged as lost first, so a fall-back real read (false in Robolectric) WOULD look like a change and make the check due.
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        val next = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 10 * day + 60_000, phoneOff(null))
        assertTrue(next, next.startsWith("not due"))
        assertEquals(1, shown().size)
    }

    private fun fullEvaluates(trigger: RecordingRiskNotice.Trigger, ticks: Int, reading: RecordingRiskReasons.Reading, startMin: Int = 0): Int =
        (startMin until startMin + ticks).count { RecordingRiskNotice.evaluate(app, trigger, 10 * day + it * 60_000L, reading).let { out -> !out.startsWith("not due") } }

    /** Design W3-G08 section 11: how many times the daily check's saved state moved (every commit stamps a new check time). */
    private fun commits(run: (Int) -> Unit, ticks: Int, startMin: Int = 0): Int {
        val prefs = app.getSharedPreferences("cv_risk_notice", 0)
        var last = prefs.getLong("check_at", 0L)
        var moved = 0
        for (i in startMin until startMin + ticks) {
            run(i)
            val now = prefs.getLong("check_at", 0L)
            if (now != last) moved++
            last = now
        }
        return moved
    }

    private fun tickAt(minute: Int, reading: RecordingRiskReasons.Reading?, trigger: RecordingRiskNotice.Trigger = RecordingRiskNotice.Trigger.TICK) =
        RecordingRiskNotice.evaluate(app, trigger, 10 * day + minute * 60_000L, reading)

    @Test
    fun `a stopped recording with a lost permission is judged once over 100 ticks`() {
        com.baba.callvault.data.AppPreferences(app).setRecordingState(com.baba.callvault.data.RecordingState.STOPPED)
        assertEquals(1, fullEvaluates(RecordingRiskNotice.Trigger.TICK, 100, phoneOff(true)))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `a notice that cannot be shown is judged once over 100 ticks`() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(1, fullEvaluates(RecordingRiskNotice.Trigger.TICK, 100, phoneOff(true)))
    }

    @Test
    fun `an unknown reading is read once per back-off window, not every tick`() {
        val unknown = holding().copy(batteryLimited = null)
        assertEquals(1, fullEvaluates(RecordingRiskNotice.Trigger.TICK, 10, unknown))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `an unreadable phone permission stays unjudged over 100 backup ticks`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(false))
        assertEquals(0, fullEvaluates(RecordingRiskNotice.Trigger.BACKUP, 100, phoneOff(null), startMin = 1))
    }

    @Test
    fun `a stopped recording with a lost permission commits its state at most once over 100 ticks`() {
        com.baba.callvault.data.AppPreferences(app).setRecordingState(com.baba.callvault.data.RecordingState.STOPPED)
        assertEquals(1, commits({ tickAt(it, phoneOff(true)) }, 100))
    }

    @Test
    fun `a notice that cannot be shown commits its state at most once over 100 ticks`() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(1, commits({ tickAt(it, phoneOff(true)) }, 100))
    }

    @Test
    fun `an unknown reading commits its state at most once over 100 ticks`() {
        val unknown = holding().copy(batteryLimited = null)
        assertTrue(commits({ tickAt(it, unknown) }, 100) <= 1)
    }

    @Test
    fun `a tick with no reading given reads the permission itself, so a judged loss that is now granted is due at once`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        // No reading given: the real read answers (granted in Robolectric), unlike a given unreadable one that is never "changed".
        val real = tickAt(1, null)
        assertTrue("a real read differs from the judged loss, so the check runs now: $real", !real.startsWith("not due"))
    }

    @Test
    fun `the backup trigger with no reading given reads the permission itself, like the tick`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        val real = tickAt(1, null, RecordingRiskNotice.Trigger.BACKUP)
        assertTrue("a real read differs from the judged loss, so the check runs now: $real", !real.startsWith("not due"))
    }

    @Test
    fun `the same judged loss with an unreadable reading given is not due, while no reading given is`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, phoneOff(true))
        assertTrue(tickAt(1, phoneOff(null)).startsWith("not due"))
        assertTrue(!tickAt(2, null).startsWith("not due"))
    }

    @Test
    fun `Home drops a reason the card dropped from the notice at once`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, holding(RiskReason.BATTERY_LIMITS, RiskReason.BACKGROUND_RESTRICTED))
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 60_000, holding(RiskReason.BACKGROUND_RESTRICTED))

        assertTrue(outcome, outcome.startsWith("updated"))
        assertEquals("Android set CallVault to \"Restricted\"", shown().single().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }
}
