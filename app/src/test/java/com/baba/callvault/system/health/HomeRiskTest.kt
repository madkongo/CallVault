package com.baba.callvault.system.health

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.health.RecordingRiskReasons.Reading
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-A3 round 2 (review M2, design section 9): what Home's refresh does, with the reader injected at readRaw. HomeViewModel needs the
 * whole app graph and no JVM test constructs it, so the refresh body is HomeRisk.refresh and a source check holds the view model to
 * calling only that (same shape as HomeListNoDriveCheckTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeRiskTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val day = RecordingRiskNoticePolicy.DAY_MS

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("cv_risk_notice", 0).edit().clear().apply()
        RecordingRiskReasons.forgetReadFailuresForTest()
    }

    @After
    fun tearDown() {
        RecordingRiskReasons.readerOverride = null
    }

    private fun shown() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    @Test
    fun `a posted battery reason that cannot be read stays on the card as unchecked and the notice stays`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, Reading(true, false, false, false))
        RecordingRiskReasons.readerOverride = { Reading(null, false, false, false) }

        val card = HomeRisk.refresh(app)

        assertEquals(listOf(RiskReason.BATTERY_LIMITS), card.reasons)
        assertEquals(setOf(RiskReason.BATTERY_LIMITS), card.unchecked)
        assertEquals(1, shown().size)
    }

    @Test
    fun `a reason that reads false takes the notice down and leaves the card`() {
        RecordingRiskNotice.evaluate(app, RecordingRiskNotice.Trigger.BOOT, 10 * day, Reading(true, false, false, false))
        RecordingRiskReasons.readerOverride = { Reading(false, false, false, false) }

        val card = HomeRisk.refresh(app)

        assertEquals(emptyList<RiskReason>(), card.reasons)
        assertTrue(shown().isEmpty())
    }

    @Test
    fun `home refresh reads once and calls only HomeRisk`() {
        val src = File("src/main/java/com/baba/callvault/ui/viewmodels/HomeViewModel.kt").readText()
        val start = src.indexOf("    fun refresh() {")
        var depth = 0
        var end = start
        for (i in src.indexOf('{', start) until src.length) {
            if (src[i] == '{') depth++
            if (src[i] == '}') { depth--; if (depth == 0) { end = i; break } }
        }
        val body = src.substring(start, end)
        assertTrue(body, body.contains("HomeRisk.refresh(appContext)"))
        assertTrue(body, body.contains("riskUnchecked = riskCard.unchecked"))
        assertTrue(body, !body.contains("RecordingRiskNotice.evaluate") && !body.contains("RecordingRiskReasons.read"))
    }
}
