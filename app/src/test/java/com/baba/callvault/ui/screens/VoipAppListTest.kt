/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.ui.screens

import com.baba.callvault.data.voip.VoipCallApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03-C (#428, #449, H6): the per-app list's groups, search and bulk-off protection, measured shapes from the OP9 (D4-pre). */
class VoipAppListTest {

    private val rec = "android.permission.RECORD_AUDIO"
    private val own = "android.permission.MANAGE_OWN_CALLS"

    private fun facts(pkg: String, label: String, launcher: Boolean = true, conn: Boolean = false, perms: List<String> = listOf(rec), system: Boolean = false) =
        AppFacts(pkg, label, launcher, conn, perms, system)

    private val whatsapp = facts("com.whatsapp", "WhatsApp", conn = true, perms = listOf(rec, own))
    private val meet = facts("com.google.android.apps.tachyon", "Meet", conn = true, perms = listOf(rec, own))
    private val google = facts("com.google.android.googlequicksearchbox", "Google", system = true)
    private val phone = facts("com.android.phone", "Phone", launcher = false, conn = true, system = true)
    private val android = facts("android", "Android System", launcher = false, conn = true, system = true)
    private val noMic = facts("com.example.nomic", "No Mic", perms = emptyList())
    private val chatgpt = facts("com.openai.chatgpt", "ChatGPT")

    private fun classify(list: List<AppFacts>, marked: Set<String> = emptySet(), seen: Set<String> = emptySet(), seeds: Set<String> = emptySet()) =
        VoipAppList.classify(list, marked, seen, seeds, emptyMap())

    @Test fun `Telecom-declaring apps are calling apps, the Google app and ChatGPT are other apps`() {
        val r = classify(listOf(whatsapp, meet, google, chatgpt))
        assertEquals(listOf("Meet", "WhatsApp"), r.callingApps.map { it.label })
        assertEquals(listOf("ChatGPT", "Google"), r.otherApps.map { it.label })
    }

    @Test fun `the platform, and an app that cannot record, never appear`() {
        val r = classify(listOf(phone, android, noMic, whatsapp))
        assertEquals(listOf("WhatsApp"), r.all.map { it.label })
    }

    @Test fun `an app with no launcher that declares a ConnectionService is listed`() {
        val r = classify(listOf(facts("com.example.dialer", "Dialer", launcher = false, conn = true)))
        assertEquals(listOf("Dialer"), r.callingApps.map { it.label })
    }

    @Test fun `seen, seeded and marked apps are calling apps and the marked one is flagged`() {
        val r = classify(listOf(chatgpt, google), marked = setOf("com.openai.chatgpt"), seen = setOf("com.google.android.googlequicksearchbox"))
        assertEquals(setOf("ChatGPT", "Google"), r.callingApps.map { it.label }.toSet())
        assertTrue(r.callingApps.single { it.label == "ChatGPT" }.isUserMarked)
        assertFalse(r.callingApps.single { it.label == "Google" }.isUserMarked)
    }

    @Test fun `LINE is a calling app from its first install`() {
        val line = facts("jp.naver.line.android", "LINE")
        assertEquals(listOf("LINE"), classify(listOf(line)).callingApps.map { it.label })
    }

    @Test fun `search matches the label and the package name`() {
        val r = classify(listOf(meet, google, whatsapp))
        assertEquals(listOf("Meet"), r.all.filter { VoipAppList.matches(it, "tachyon") }.map { it.label })
        assertEquals(listOf("Meet"), r.all.filter { VoipAppList.matches(it, "MEET") }.map { it.label })
        assertEquals(listOf("Google"), r.all.filter { VoipAppList.matches(it, "googlequicksearchbox") }.map { it.label })
        assertEquals(3, r.all.count { VoipAppList.matches(it, "  ") })
    }

    @Test fun `turn all off lists by name and never touches a protected app`() {
        val r = classify(listOf(whatsapp, meet, google, chatgpt))
        val targets = VoipAppList.turnOffTargets(r.otherApps, excluded = emptySet())
        assertEquals(listOf("ChatGPT", "Google"), targets.map { it.label })
        assertTrue(VoipAppList.turnOffTargets(r.callingApps, excluded = emptySet()).isEmpty())
        assertEquals(listOf("Meet", "WhatsApp"), VoipAppList.staysOn(r.callingApps, excluded = emptySet()).map { it.label })
        // an app that is already off is neither switched off again nor named as staying on
        assertEquals(listOf("Meet"), VoipAppList.staysOn(r.callingApps, excluded = setOf("com.whatsapp")).map { it.label })
        assertEquals(listOf("Google"), VoipAppList.turnOffTargets(r.otherApps, excluded = setOf("com.openai.chatgpt")).map { it.label })
    }

    @Test fun `a pending app that is only voice-seen stays in Other until it is seen in a call or marked`() {
        val r = VoipAppList.classify(listOf(chatgpt), emptySet(), emptySet(), emptySet(), mapOf("com.openai.chatgpt" to VoipCallApps.PairSeen("com.openai.chatgpt", 2, 1L)))
        assertEquals(listOf("ChatGPT"), r.otherApps.map { it.label })
        assertEquals(2, r.otherApps.single().voiceSeen?.count)
    }
}
