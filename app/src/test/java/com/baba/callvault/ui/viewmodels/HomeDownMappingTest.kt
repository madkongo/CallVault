/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.viewmodels

import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.RecorderDownAlertRunner
import com.baba.callvault.services.recording.RecorderDownState
import com.baba.callvault.ui.viewmodels.HomeViewModel.HomeStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * G07-B §3.3 (N2-073, #244): Home maps every down notice to a card in the notification's own words, and never reads Ready
 * while a recorder-down alert is up.
 */
class HomeDownMappingTest {

    @Before
    fun setUp() { RecorderDownState.alerted = false }

    @After
    fun tearDown() { RecorderDownState.alerted = false }

    private fun map(notice: ReadinessNotice, alerted: Boolean = false) = HomeViewModel.statusForNotice(notice, recorderDownAlerted = alerted)

    @Test fun `needs wifi rows are unchanged`() {
        assertEquals(HomeStatus.NEEDS_WIFI, map(ReadinessNotice.NEEDS_WIFI))
        assertEquals(HomeStatus.NEEDS_WIFI, map(ReadinessNotice.NEEDS_WIFI_TO_RESTART))
    }
    @Test fun `auto blocker and wd off are unchanged`() {
        assertEquals(HomeStatus.AUTO_BLOCKER, map(ReadinessNotice.AUTO_BLOCKER))
        assertEquals(HomeStatus.WD_OFF_BY_USER, map(ReadinessNotice.WD_OFF_BY_USER))
    }
    @Test fun `the allow prompt has its own card`() = assertEquals(HomeStatus.WIFI_ALLOW_PROMPT, map(ReadinessNotice.WIFI_UP_ALLOW_PROMPT))
    @Test fun `no debugging has its own card`() = assertEquals(HomeStatus.NO_DEBUGGING, map(ReadinessNotice.NO_DEBUGGING))
    @Test fun `Shizuku not running and no permission are the existing Shizuku card`() {
        assertEquals(HomeStatus.SHIZUKU_NOT_READY, map(ReadinessNotice.SHIZUKU_NOT_RUNNING))
        assertEquals(HomeStatus.SHIZUKU_NOT_READY, map(ReadinessNotice.SHIZUKU_NO_PERMISSION))
    }
    @Test fun `Shizuku no bind and killed have their own cards`() {
        assertEquals(HomeStatus.SHIZUKU_NO_BIND, map(ReadinessNotice.SHIZUKU_NO_BIND))
        assertEquals(HomeStatus.SHIZUKU_KILLED, map(ReadinessNotice.SHIZUKU_KILLED))
    }
    @Test fun `stuck stays with the streak`() = assertNull(map(ReadinessNotice.STUCK, alerted = true))
    @Test fun `starting before the alert stays ready, after it reads recording is down`() {
        assertNull(map(ReadinessNotice.STARTING, alerted = false))
        assertEquals(HomeStatus.RECORDER_DOWN, map(ReadinessNotice.STARTING, alerted = true))
    }
    @Test fun `pairing lost and the ready notices map to nothing`() {
        listOf(ReadinessNotice.PAIRING_LOST, ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED, ReadinessNotice.MIC_OFF,
            ReadinessNotice.PHONE_PERMISSION_OFF)
            .forEach { assertNull(it.name, map(it, alerted = true)) }
    }

    @Test
    fun `no notice that names a down cause reads ready, and no new card is ready`() {
        ReadinessNotice.entries.filter { it !in setOf(ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED, ReadinessNotice.MIC_OFF, ReadinessNotice.PHONE_PERMISSION_OFF, ReadinessNotice.PAIRING_LOST, ReadinessNotice.STUCK,
            // Armed on a trusted Wi-Fi: the next call IS recorded (G04-E design §7.3/§7.4), so nothing is down.
            ReadinessNotice.ARMED_FOR_CALLS) }
            .forEach { assertTrue(it.name, map(it, alerted = true) != null) }
        listOf(HomeStatus.ARMED_NO_WIFI, HomeStatus.ARMED_CHECKING, HomeStatus.ARMED_NEEDS_ALLOW, HomeStatus.ARMED_NETWORK_UNREADABLE,
            HomeStatus.WIFI_ALLOW_PROMPT, HomeStatus.NO_DEBUGGING, HomeStatus.SHIZUKU_NO_BIND, HomeStatus.SHIZUKU_KILLED, HomeStatus.RECORDER_DOWN)
            .forEach { assertFalse(it.name, it.isReady) }
    }

    @Test
    fun `armed on a trusted network is ready, every other armed state is its own card`() {
        assertNull(map(ReadinessNotice.ARMED_FOR_CALLS))
        assertEquals(HomeStatus.ARMED_NO_WIFI, map(ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI))
        assertEquals(HomeStatus.ARMED_CHECKING, map(ReadinessNotice.ARMED_CHECKING))
        assertEquals(HomeStatus.ARMED_NEEDS_ALLOW, map(ReadinessNotice.ARMED_NEEDS_ALLOW))
        assertEquals(HomeStatus.ARMED_NETWORK_UNREADABLE, map(ReadinessNotice.ARMED_NETWORK_UNREADABLE))
    }

    @Test
    fun `the armed cards use the notification's own words`() {
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_no_wifi_text, HomeStatus.ARMED_NO_WIFI.suggestionResId)
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_checking_text, HomeStatus.ARMED_CHECKING.suggestionResId)
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_allow_text, HomeStatus.ARMED_NEEDS_ALLOW.suggestionResId)
        assertEquals(com.baba.callvault.R.string.g04e_notif_armed_unreadable_text, HomeStatus.ARMED_NETWORK_UNREADABLE.suggestionResId)
    }

    @Test
    fun `the card uses the notification's own words`() {
        // BabApps #554 H-2: the card reads the design's S-13 (steps, plus the RSA-key warning), the notice's S-12 title.
        assertEquals(com.baba.callvault.R.string.readiness_allow_wifi_card_body, HomeStatus.WIFI_ALLOW_PROMPT.suggestionResId)
        assertEquals(com.baba.callvault.R.string.notif_readiness_no_debugging_text, HomeStatus.NO_DEBUGGING.suggestionResId)
        assertEquals(com.baba.callvault.R.string.notif_readiness_shizuku_no_bind_text, HomeStatus.SHIZUKU_NO_BIND.suggestionResId)
        assertEquals(com.baba.callvault.R.string.notif_readiness_shizuku_killed_text, HomeStatus.SHIZUKU_KILLED.suggestionResId)
        assertEquals(com.baba.callvault.R.string.notif_health_down_generic_text, HomeStatus.RECORDER_DOWN.suggestionResId)
    }

    // ---- RecorderDownState follows the R1 alert ----

    private class Rig {
        var now = 0L
        var off = false
        val runner = RecorderDownAlertRunner(
            isSwitchedOff = { off }, nowMs = { now },
            describeCause = { RecorderDownAlertRunner.Cause(com.baba.callvault.services.recording.ReadinessNotice.STARTING, "x", shizukuMode = false) },
            post = { false }, clear = {}, alwaysOnLog = {},
        )
        fun tick(alive: Boolean) { runner.onTick(alive); now += 60_000L }
    }

    @Test
    fun `the alert sets the state when it posts, even when the notification could not be shown, and a recovery clears it`() {
        val rig = Rig()
        repeat(2) { rig.tick(false) }
        assertFalse(RecorderDownState.alerted)
        repeat(4) { rig.tick(false) }
        assertTrue(RecorderDownState.alerted)

        rig.tick(true)

        assertFalse(RecorderDownState.alerted)
    }

    @Test
    fun `the keep-alive stopping clears the state`() {
        val rig = Rig()
        repeat(6) { rig.tick(false) }
        assertTrue(RecorderDownState.alerted)

        rig.runner.onServiceStopping(RecorderDownAlertRunner.StopCause.SERVICE_DESTROYED)

        assertFalse(RecorderDownState.alerted)
    }
}
