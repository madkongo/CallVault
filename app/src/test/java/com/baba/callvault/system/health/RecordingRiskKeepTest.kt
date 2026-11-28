package com.baba.callvault.system.health

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.health.RecordingRiskReasons.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G12-A3 (BabApps #442, design W3-G12 section 2.4): an unreadable risk reading keeps a posted notice on EVERY trigger,
 * Home included; and every outcome reaches the always-on log once per change, as the class and enum names only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingRiskKeepTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val day = RecordingRiskNoticePolicy.DAY_MS
    private val prefs get() = app.getSharedPreferences("cv_risk_notice", 0)

    private val batteryHolds = Reading(true, false, false, false)
    private val batteryUnreadable = Reading(null, false, false, false)
    private val allClear = Reading(false, false, false, false)

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        prefs.edit().clear().apply()
        RecordingRiskReasons.forgetReadFailuresForTest()
    }

    private fun shown() = shadowOf(manager).allNotifications
    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun post() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, batteryHolds)
        assertEquals(1, shown().size)
    }

    @Test
    fun `an unreadable posted reason keeps the notice when Home evaluates`() {
        post()

        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 60_000, batteryUnreadable)

        assertTrue(outcome, outcome.startsWith("idle"))
        assertEquals(1, shown().size)
    }

    @Test
    fun `an unreadable posted reason keeps the notice on the tick and at boot, and the next read after the backoff reads again, no day's wait`() {
        post()
        val checkAt = prefs.getLong("check_at", -1)

        val tick = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 12 * day, batteryUnreadable)
        val boot = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 12 * day + 1, batteryUnreadable)

        assertTrue(tick, tick.startsWith("skipped"))
        assertTrue(boot, boot.startsWith("skipped"))
        assertEquals(1, shown().size)
        assertEquals("an unknown skip must not move lastCheckAt", checkAt, prefs.getLong("check_at", -1))
        val soon = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 12 * day + 60_000, allClear)
        assertTrue("the re-read backs off while nothing changes: $soon", soon.startsWith("not due"))
        val next = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 12 * day + RecordingRiskNotice.RETRY_MS + 1, allClear)
        assertTrue("the next read after the backoff, no day's wait: $next", next.startsWith("cancelled"))
    }

    @Test
    fun `a posted reason that reads false still takes the notice down on Home`() {
        post()
        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 60_000, allClear)
        assertTrue(outcome, outcome.startsWith("cancelled"))
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `the unknown outcome reaches the always-on log once, not on every evaluation`() {
        post()
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 60_000, batteryUnreadable)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 120_000, batteryUnreadable)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 180_000, batteryUnreadable)

        val lines = log().lines().filter { it.contains("risk notice (home): idle") }
        assertEquals(log(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("unknown=BATTERY_LIMITS"))
    }

    @Test
    fun `a posted notice reaches the always-on log with its reasons and nothing else`() {
        post()
        val line = log().lines().single { it.contains("risk notice (boot): posted") }
        assertTrue(line, line.contains("reasons=BATTERY_LIMITS"))
        assertTrue(line, line.contains("unknown=none"))
    }

    @Test
    fun `a failing read is one always-on line per change, with the class only`() {
        val broken = object : android.content.ContextWrapper(app) {
            override fun getSystemService(name: String): Any = throw IllegalStateException("secret detail 0544557278")
        }
        RecordingRiskReasons.readRaw(broken)
        RecordingRiskReasons.readRaw(broken)

        val lines = log().lines().filter { it.contains("risk read unknown: BACKGROUND_RESTRICTION (IllegalStateException)") }
        assertEquals("once per (what, class): ${log()}", 1, lines.size)
        assertFalse(log(), log().contains("secret detail"))
        assertFalse(log(), log().contains("0544557278"))
    }

    @Test
    fun `an unreadable microphone store reads as unreadable, not as none`() {
        val broken = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = throw IllegalStateException("boom")
        }
        assertTrue(RecordingRiskReasons.micUnreadable(RecordingRiskReasons.readRaw(broken)))
    }

    @Test
    fun `a persistent unknown is one line across the tick and Home, not one per trigger`() {
        post()
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 12 * day, batteryUnreadable)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 12 * day + 1_000, batteryUnreadable)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 12 * day + RecordingRiskNotice.RETRY_MS + 1, batteryUnreadable)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 12 * day + RecordingRiskNotice.RETRY_MS + 2, batteryUnreadable)

        val lines = log().lines().filter { it.contains("unknown=BATTERY_LIMITS") && it.contains("risk notice") }
        assertEquals(log(), 1, lines.size)
    }

    @Test
    fun `a change of the set gives a second line`() {
        post()
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 1_000, batteryUnreadable)
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.HOME, 10 * day + 2_000, Reading(null, null, false, false))

        val lines = log().lines().filter { it.contains("risk notice (home): idle") }
        assertEquals(log(), 2, lines.size)
        assertTrue(lines.last(), lines.last().contains("unknown=BATTERY_LIMITS,BACKGROUND_RESTRICTED"))
    }

    @Test
    fun `a reason read as gone leaves the notice while an unreadable one stays, and the card agrees`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, Reading(true, true, false, false))
        val mixed = Reading(batteryLimited = false, backgroundRestricted = null, hibernation = false, notificationsOff = false)

        val outcome = RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.TICK, 12 * day, mixed)

        assertTrue(outcome, outcome.startsWith("updated"))
        val text = shown().single().extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertEquals("Android set CallVault to \"Restricted\"", text)
        assertEquals(setOf(RiskReason.BACKGROUND_RESTRICTED), RecordingRiskNotice.postedSet(app))
        assertEquals(listOf(RiskReason.BACKGROUND_RESTRICTED), RecordingRiskReasons.forCard(mixed, RecordingRiskNotice.postedSet(app)).reasons)
    }
}
