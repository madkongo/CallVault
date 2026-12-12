/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.OemKillNotice.State
import com.baba.callvault.system.health.OemKillNotice.Variant
import com.baba.callvault.system.health.OemKillNotice.Why
import com.baba.callvault.system.health.OemKillText.ExitCause
import com.baba.callvault.system.health.OemKillText.Feature
import com.baba.callvault.system.health.OemKillText.Maker
import com.baba.callvault.system.health.OemKillWording.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.TimeZone

/**
 * BabApps #558 (reporter 001, Redmi "emerald", HyperOS 3, 2.5.2): five kills "OTHER 125 OneKeyClean" (Clear all in Recents) each gave the
 * CLOSED_UNCONFIRMED card with battery advice, on a phone that was battery-exempt and unrestricted, and the first card after the update told a
 * kill from 2.5.1 days. The record shape below is the reporter's.
 */
class OemKill558Test {

    private val pkg = "com.baba.callvault"
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 100 * day

    private fun oneKeyClean(ago: Long) = ExitRecord(now - ago, ApplicationExitInfo.REASON_OTHER, "OneKeyClean", 4000, pkg, 125)
    private val clearAll = ExitCause.OemGesture(Maker.XIAOMI, Feature.ONE_KEY_CLEAN)
    private val swipe = ExitCause.OemGesture(Maker.XIAOMI, Feature.SWIPE_CLEAN)
    private val smartClean = ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN)
    private val unnamed = ExitCause.OemAuto(Maker.XIAOMI, Feature.NONE)

    // ---- 1. a Recents clean is always told as a Recents clean ----

    @Test
    fun `clear all in recents gets the recents text in every variant but the cap, never the battery text`() {
        for (variant in listOf(Variant.PHONE_CLOSED, Variant.CLOSED_UNCONFIRMED, Variant.CLOSED_AGAIN)) {
            for (free in listOf(true, false, null)) {
                assertEquals("$variant battery free $free", Text.RECENTS_CLEAR_ALL, OemKillWording.textOf(variant, clearAll, free))
                assertEquals("$variant battery free $free", Text.RECENTS_SWIPE, OemKillWording.textOf(variant, swipe, free))
            }
        }
        assertEquals("the cap is the recorder's own word: it will not bring the app back today", Text.CAPPED, OemKillWording.textOf(Variant.CAPPED, clearAll, true))
    }

    @Test
    fun `the reporter's OneKeyClean record is a recents gesture and reaches the clear-all text with no recorder fact`() {
        val kills = OemKillNotice.consider(listOf(oneKeyClean(hour)), pkg)
        val decision = OemKillNotice.decide(kills, State(), now, true, null)
        assertEquals(Variant.CLOSED_UNCONFIRMED, decision.card)
        assertEquals(Text.RECENTS_CLEAR_ALL, OemKillWording.textOf(decision.card!!, decision.kill!!.cause, true))
    }

    @Test
    fun `the recents texts carry the time and the lock step and no battery advice`() {
        val strings = englishStrings()
        for (key in listOf("oem_kill_recents_clear_all", "oem_kill_recents_swipe")) {
            val text = strings.getValue(key)
            assertTrue("$key names the time", text.contains("%1\$s"))
            assertTrue("$key keeps the count suffix", text.contains("%2\$s"))
            assertTrue("$key says how to lock it", text.contains("lock", ignoreCase = true) && text.contains("Recents"))
            assertFalse("$key gives no battery advice", text.contains("battery", ignoreCase = true))
        }
        assertTrue(strings.getValue("oem_kill_recents_clear_all").contains("Clear all"))
    }

    @Test
    fun `the time is the clock alone on the same day and the date with it otherwise`() {
        val zone = TimeZone.getTimeZone("UTC")
        val morning = 100 * day + 8 * hour + 30 * 60_000L
        assertTrue(OemKillWording.sameDay(morning, morning + 2 * hour, zone))
        assertFalse(OemKillWording.sameDay(morning - 9 * hour, morning, zone))
    }

    // ---- 2. no battery advice when battery use is already free ----

    @Test
    fun `an unconfirmed kill on a battery-exempt unrestricted phone does not ask to allow battery use`() {
        assertEquals(Text.UNCONFIRMED_EXEMPT, OemKillWording.textOf(Variant.CLOSED_UNCONFIRMED, smartClean, true))
        assertEquals(Text.UNCONFIRMED, OemKillWording.textOf(Variant.CLOSED_UNCONFIRMED, smartClean, false))
        assertEquals("unreadable is not proof of exempt: the advice stays", Text.UNCONFIRMED, OemKillWording.textOf(Variant.CLOSED_UNCONFIRMED, smartClean, null))
        assertEquals(Text.GENERIC_EXEMPT, OemKillWording.textOf(Variant.PHONE_CLOSED, unnamed, true))
        assertEquals(Text.GENERIC, OemKillWording.textOf(Variant.PHONE_CLOSED, unnamed, null))
        assertEquals("the Honor text names Honor's own screen, not Android's battery list", Text.HONOR, OemKillWording.textOf(Variant.PHONE_CLOSED, smartClean, true))
    }

    @Test
    fun `battery is free only when both reads say so`() {
        assertEquals(true, OemKillWording.batteryFree(batteryLimited = false, backgroundRestricted = false))
        assertEquals(false, OemKillWording.batteryFree(batteryLimited = true, backgroundRestricted = false))
        assertEquals(false, OemKillWording.batteryFree(batteryLimited = false, backgroundRestricted = true))
        assertEquals(false, OemKillWording.batteryFree(batteryLimited = true, backgroundRestricted = null))
        assertNull(OemKillWording.batteryFree(batteryLimited = null, backgroundRestricted = false))
        assertNull(OemKillWording.batteryFree(batteryLimited = false, backgroundRestricted = null))
    }

    @Test
    fun `the exempt texts give no battery advice`() {
        val strings = englishStrings()
        for (key in listOf("oem_kill_unconfirmed_exempt", "oem_kill_generic_exempt")) {
            val text = strings.getValue(key)
            assertFalse("$key must not ask to allow battery use: ${text}", Regex("""allow[^.]*battery""", RegexOption.IGNORE_CASE).containsMatchIn(text))
            assertTrue("$key keeps the count suffix", text.contains("%1\$s"))
        }
    }

    // ---- 3. kills from before the install or update never make a card ----

    @Test
    fun `a kill from before the current install is not told, a kill after it is`() {
        val installedAt = now - 2 * day
        val kills = OemKillNotice.consider(listOf(oneKeyClean(3 * day)), pkg)
        val before = OemKillNotice.decide(kills, State(), now, true, null, installedAtMs = installedAt)
        assertNull("the 2.5.1-days kill makes no card", before.card)
        assertFalse(before.notify)
        assertEquals(Why.BEFORE_INSTALL, before.why)

        val after = OemKillNotice.decide(OemKillNotice.consider(listOf(oneKeyClean(3 * day), oneKeyClean(hour)), pkg), State(), now, true, null, installedAtMs = installedAt)
        assertEquals(Variant.CLOSED_UNCONFIRMED, after.card)
        assertEquals(now - hour, after.kill!!.atMillis)
    }

    @Test
    fun `an unknown install time keeps every kill, as before`() {
        val kills = OemKillNotice.consider(listOf(oneKeyClean(3 * day)), pkg)
        assertEquals(Why.CARD, OemKillNotice.decide(kills, State(), now, true, null, installedAtMs = 0L).why)
    }

    @Test
    fun `the counts and the report use only kills since the install`() {
        val kills = OemKillNotice.consider(listOf(oneKeyClean(3 * day), oneKeyClean(hour)), pkg)
        assertEquals(listOf(now - hour), OemKillNotice.sinceInstall(kills, now - 2 * day).map { it.atMillis })
        assertEquals(2, OemKillNotice.sinceInstall(kills, 0L).size)
    }

    // ---- 5. every decision is one always-on line ----

    @Test
    fun `the decision line names the exit reason, the variant, the text and why it was shown or not`() {
        val kills = OemKillNotice.consider(listOf(oneKeyClean(hour)), pkg)
        val shown = OemKillNotice.decide(kills, State(), now, true, null)
        val line = OemKillDecisionLog.line(shown, OemKillWording.textOf(shown.card!!, shown.kill!!.cause, true), true).render()
        assertTrue(line, line.contains("exit reason 13"))
        assertTrue(line, line.contains("cause OEM_GESTURE"))
        assertTrue(line, line.contains("feature ONE_KEY_CLEAN"))
        assertTrue(line, line.contains("variant CLOSED_UNCONFIRMED"))
        assertTrue(line, line.contains("text RECENTS_CLEAR_ALL"))
        assertTrue(line, line.contains("shown true"))
        assertTrue(line, line.contains("why CARD"))
        assertTrue(line, line.contains("battery free YES"))

        val old = OemKillNotice.decide(kills, State(), now, true, null, installedAtMs = now - 1)
        val quiet = OemKillDecisionLog.line(old, Text.NONE, null).render()
        assertTrue(quiet, quiet.contains("exit reason 13"))
        assertTrue(quiet, quiet.contains("variant NONE"))
        assertTrue(quiet, quiet.contains("shown false"))
        assertTrue(quiet, quiet.contains("why BEFORE_INSTALL"))
        assertTrue(quiet, quiet.contains("battery free UNKNOWN"))
    }

    @Test
    fun `a decision with no kill has no decision line`() {
        assertNull(OemKillDecisionLog.lineOrNull(OemKillNotice.decide(emptyList(), State(), now, true, null), Text.NONE, true))
    }

    private fun englishStrings(): Map<String, String> {
        var dir: File? = File(System.getProperty("user.dir")!!).absoluteFile
        while (dir != null) {
            val res = listOf(File(dir, "src/main/res/values"), File(dir, "app/src/main/res/values")).firstOrNull { it.isDirectory }
            if (res != null) {
                val pattern = Regex("""<string name="([a-z0-9_]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
                return res.listFiles()!!.filter { it.name.endsWith(".xml") }
                    .flatMap { f -> pattern.findAll(f.readText()).map { it.groupValues[1] to it.groupValues[2] }.toList() }.toMap()
            }
            dir = dir.parentFile
        }
        error("values/ not found")
    }
}
