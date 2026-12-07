/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.OemKillText.ExitCause
import com.baba.callvault.system.health.OemKillText.Feature
import com.baba.callvault.system.health.OemKillText.Maker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #533 design 2.2: who closed the app, read from Android's exit reason and text. Fixtures are real report lines, digits as written. */
class OemKillTextTest {

    private val OTHER = 13
    private val SIGNALED = 2
    private val LOW_MEMORY = 3
    private val USER_REQUESTED = 10
    private val CRASH = 4

    private fun c(reason: Int, text: String?, importance: Int? = 125) = OemKillText.classify(reason, text, importance)

    @Test
    fun `honor SmartClean is the phone's automatic cleaner`() {
        assertEquals(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN), c(OTHER, "iAwareR[SmartClean] -1ms(fg-service)"))
    }

    @Test
    fun `honor LowMem and LowMemQuick are memory kills by honor`() {
        assertEquals(ExitCause.Memory(Maker.HONOR_HUAWEI, Feature.LOW_MEM), c(SIGNALED, "iAwareR[LowMemQuick](fg-service) -1ms"))
        assertEquals(ExitCause.Memory(Maker.HONOR_HUAWEI, Feature.LOW_MEM), c(SIGNALED, "iAwareR[LowMem](fg-service) -1ms"))
    }

    @Test
    fun `PowerGenie force stop from system with an iAware tag is the phone, not the user`() {
        val text = "[FORCE STOP] stop com.baba.callvault due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms"
        assertEquals(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.POWER_GENIE), c(USER_REQUESTED, text, 100))
    }

    @Test
    fun `a Settings force stop wins over an iAware tag that follows it`() {
        val text = "[FORCE STOP] stop com.baba.callvault due to from pid 3011 (com.android.settings) iAwareR[PowerGenie x] -1ms"
        assertTrue(c(USER_REQUESTED, text) is ExitCause.User)
    }

    @Test
    fun `launcher and systemui callers are the user`() {
        for (caller in listOf("com.android.launcher3", "com.miui.home", "com.sec.android.app.launcher", "com.android.systemui")) {
            assertTrue(caller, c(USER_REQUESTED, "[FORCE STOP] stop com.baba.callvault due to from pid 77 ($caller)") is ExitCause.User)
        }
    }

    @Test
    fun `from system with no oem tag is unknown, which is treated as a user stop`() {
        assertTrue(c(USER_REQUESTED, "[FORCE STOP] stop com.baba.callvault due to from pid 5 (system)") is ExitCause.Unknown)
    }

    @Test
    fun `from pid with no name (adb am force-stop) is the user`() {
        assertTrue(c(USER_REQUESTED, "stop com.baba.callvault due to from pid 4242") is ExitCause.User)
    }

    @Test
    fun `active apps stop and key shortcut are the user`() {
        assertTrue(c(USER_REQUESTED, "[STOP APP] fully stop com.baba.callvault/0 by user request") is ExitCause.User)
        assertTrue(c(USER_REQUESTED, "stop com.baba.callvault due to key shortcut") is ExitCause.User)
    }

    @Test
    fun `vivo single-cleaner force stop and cleaner kills are the phone`() {
        assertEquals(ExitCause.OemAuto(Maker.VIVO, Feature.CLEANER), c(USER_REQUESTED, "[FORCE STOP] stop com.baba.callvault due to single-cleaner"))
        assertEquals(ExitCause.OemAuto(Maker.VIVO, Feature.CLEANER), c(LOW_MEMORY, "cleaner", 400))
        assertEquals(ExitCause.OemAuto(Maker.VIVO, Feature.CLEANER), c(LOW_MEMORY, "single-cleaner"))
    }

    @Test
    fun `xiaomi lock screen clean under USER_REQUESTED is automatic even with no stop in the text`() {
        assertEquals(ExitCause.OemAuto(Maker.XIAOMI, Feature.LOCK_CLEAN), c(USER_REQUESTED, "LockScreenClean", 400))
    }

    @Test
    fun `xiaomi Recents clean-ups are gestures`() {
        assertEquals(ExitCause.OemGesture(Maker.XIAOMI, Feature.ONE_KEY_CLEAN), c(OTHER, "OneKeyClean"))
        assertEquals(ExitCause.OemGesture(Maker.XIAOMI, Feature.SWIPE_CLEAN), c(OTHER, "SwipeUpClean", 400))
    }

    @Test
    fun `memory kills`() {
        assertEquals(ExitCause.Memory(Maker.OPLUS, Feature.GAME_MEMORY), c(OTHER, "[UNKNOWN] grp(gameLowFree)[(fg-service){fg-service}]"))
        assertEquals(ExitCause.Memory(null, Feature.MEMORY), c(OTHER, "normal_mem_pressure", 400))
        assertEquals(ExitCause.Memory(null, Feature.MEMORY), c(LOW_MEMORY, null))
    }

    @Test
    fun `an unnamed background kill stays a background kill`() {
        assertEquals(ExitCause.Background, c(OTHER, "[KILL UID] Foreground kill"))
        assertEquals(ExitCause.Background, c(OTHER, "AL_Kill : over 3 sec", 400))
        assertEquals(ExitCause.Background, c(OTHER, null))
    }

    @Test
    fun `matching is case blind`() {
        assertEquals(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN), c(OTHER, "IAWAREr[smartclean] -1ms"))
    }

    @Test
    fun `an iAware tag that is not SmartClean PowerGenie or LowMem is not the phone's kill (GP-M1)`() {
        assertEquals(ExitCause.Background, c(OTHER, "iAwareK[TooManyEmpty]", 400))
        assertFalse(OemKillText.isPhoneCause(c(OTHER, "iAwareK[TooManyEmpty]", 400)))
    }

    @Test
    fun `a stop the system made with an unnamed iAware tag is unknown, so the app is left alone (GP-M1)`() {
        val cause = c(USER_REQUESTED, "stop com.baba.callvault due to from pid 1234 (system) iAwareR[CloseHeavyApp]")
        assertEquals(ExitCause.Unknown(null), cause)
        assertFalse(OemKillText.isPhoneCause(cause))
    }

    @Test
    fun `a stop the system made with a named iAware tag stays the phone's (GP-M1 allow-list)`() {
        assertEquals(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.POWER_GENIE), c(USER_REQUESTED, "stop com.baba.callvault due to from pid 1 (system) iAwareR[PowerGenie] x"))
        assertEquals(ExitCause.Memory(Maker.HONOR_HUAWEI, Feature.LOW_MEM), c(USER_REQUESTED, "[FORCE STOP] from pid 1 (system) iAwareR[LowMem] x"))
    }

    @Test
    fun `update crash and closed keep their kinds`() {
        assertEquals(ExitCause.Update, c(USER_REQUESTED, "stop com.baba.callvault due to installPackageLI"))
        assertEquals(ExitCause.Crash, c(CRASH, "crash"))
        assertEquals(ExitCause.Closed, c(USER_REQUESTED, null))
        assertEquals(ExitCause.Closed, c(USER_REQUESTED, "remove task"))
    }

    @Test
    fun `unknown stop text is unknown`() {
        assertTrue(c(USER_REQUESTED, "stop com.baba.callvault due to some new thing") is ExitCause.Unknown)
    }

    @Test
    fun `every cause has a closed log word`() {
        val words = listOf(
            c(OTHER, "iAwareR[SmartClean]"), c(USER_REQUESTED, "from pid 1"), c(OTHER, null), c(CRASH, null),
            c(OTHER, "OneKeyClean"), c(LOW_MEMORY, null), c(USER_REQUESTED, null), c(USER_REQUESTED, "stop x due to installPackageLI"),
            c(USER_REQUESTED, "stop x due to wat"),
        ).map { it.word() }
        words.forEach { assertTrue(it, Regex("[A-Z_]+").matches(it)) }
    }
}
