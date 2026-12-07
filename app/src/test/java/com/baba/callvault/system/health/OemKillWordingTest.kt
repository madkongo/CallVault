/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.phone.Rom
import com.baba.callvault.system.phone.RomFamily
import com.baba.callvault.system.health.OemKillText.ExitCause
import com.baba.callvault.system.health.OemKillText.Feature
import com.baba.callvault.system.health.OemKillText.Maker
import com.baba.callvault.system.health.OemKillWording.Body
import com.baba.callvault.system.health.OemKillWording.Where
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #533 design 3.3: the words are chosen from the exit's text, and the Honor path from the ROM version. */
class OemKillWordingTest {

    @Test
    fun `the body follows the cause, not the brand`() {
        assertEquals(Body.HONOR, OemKillWording.bodyOf(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN)))
        assertEquals(Body.HONOR, OemKillWording.bodyOf(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.POWER_GENIE)))
        assertEquals("a memory kill never blames App launch", Body.MEMORY, OemKillWording.bodyOf(ExitCause.Memory(Maker.HONOR_HUAWEI, Feature.LOW_MEM)))
        assertEquals(Body.MEMORY, OemKillWording.bodyOf(ExitCause.Memory(Maker.OPLUS, Feature.GAME_MEMORY)))
        assertEquals(Body.LOCK_CLEAN, OemKillWording.bodyOf(ExitCause.OemAuto(Maker.XIAOMI, Feature.LOCK_CLEAN)))
        assertEquals(Body.RECENTS_CLEAN, OemKillWording.bodyOf(ExitCause.OemGesture(Maker.XIAOMI, Feature.ONE_KEY_CLEAN)))
        assertEquals(Body.RECENTS_CLEAN, OemKillWording.bodyOf(ExitCause.OemGesture(Maker.XIAOMI, Feature.SWIPE_CLEAN)))
        assertEquals(Body.VIVO, OemKillWording.bodyOf(ExitCause.OemAuto(Maker.VIVO, Feature.CLEANER)))
        assertEquals("an automatic kill with no named feature gets the generic text, not the App launch steps", Body.GENERIC, OemKillWording.bodyOf(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.NONE)))
    }

    @Test
    fun `only the two honor features carry a product word`() {
        assertEquals("SmartClean", OemKillWording.featureWord(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN)))
        assertEquals("PowerGenie", OemKillWording.featureWord(ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.POWER_GENIE)))
        assertNull(OemKillWording.featureWord(ExitCause.OemAuto(Maker.VIVO, Feature.CLEANER)))
        assertNull(OemKillWording.featureWord(ExitCause.Background))
    }

    @Test
    fun `the count suffix is a number and a sign, empty for one`() {
        assertEquals("", OemKillWording.countSuffix(0))
        assertEquals("", OemKillWording.countSuffix(1))
        assertEquals(" (3×)", OemKillWording.countSuffix(3))
    }

    @Test
    fun `the path follows the ROM version`() {
        assertEquals(Where.MAGICOS, OemKillWording.whereOf(Rom(RomFamily.MAGICOS, "11.0.0")))
        assertEquals(Where.MAGICOS, OemKillWording.whereOf(Rom(RomFamily.MAGICOS, null)))
        assertEquals(Where.EMUI, OemKillWording.whereOf(Rom(RomFamily.EMUI, "EmotionUI_10.1.0")))
        assertEquals(Where.EMUI, OemKillWording.whereOf(Rom(RomFamily.EMUI, "9.1")))
        assertEquals(Where.EMUI_OLD, OemKillWording.whereOf(Rom(RomFamily.EMUI, "EmotionUI_8.0.0")))
        assertEquals("an unreadable version prints the search hint", Where.UNKNOWN, OemKillWording.whereOf(Rom(RomFamily.EMUI, null)))
        assertEquals(Where.UNKNOWN, OemKillWording.whereOf(Rom(RomFamily.UNKNOWN, null)))
        assertEquals(Where.UNKNOWN, OemKillWording.whereOf(Rom(RomFamily.MIUI, "14")))
    }
}
