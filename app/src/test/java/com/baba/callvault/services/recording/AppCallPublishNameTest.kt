/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.HONOR_DIALER_TEMPLATE
import com.baba.callvault.utils.RecordingFileNameFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Date
import java.util.TimeZone

/**
 * BabApps #560 T1, T2: the name an app call is published under. The template is used only when it can carry an app call; every
 * other case keeps the `_voip` name byte for byte, with the reason word the call-end line prints.
 */
class AppCallPublishNameTest {

    private val stamp = "20261126_194804.850+0200"
    private val legacy = "${stamp}_out_voip-WhatsApp_Dana.ogg"

    @Test
    fun `T1 an app call's empty direction, number and cross-country drop with one separator each`() {
        val name = RecordingFileNameFormatter.renderTemplate(
            template = "{date}_{direction}_{source}_{phone_number}_{cross_country}_{contact_name}",
            startedAt = Date(1_795_722_484_850L), direction = "", phone = "", contact = "Dana", crossCountry = "",
            timeZone = TimeZone.getTimeZone("UTC"), source = "WhatsApp",
        )
        assertEquals("20261126_194804.850+0000_WhatsApp_Dana", name)
    }

    @Test
    fun `T2 an eligible template names the app call, with the same stamp, app, direction and caller`() {
        val r = AppCallPublishName.resolve(legacy, "{date}_{direction}_{source}_{phone_number}_{contact_name}")
        assertEquals("${stamp}_out_WhatsApp_Dana.ogg", r.name)
        assertEquals("WhatsApp", r.label)
        assertNull(r.reason)
        // No direction proven, no caller: both tags go, and a label with a space keeps it ("WhatsApp Business" finds its icon).
        val bare = AppCallPublishName.resolve("${stamp}_voip-WhatsApp Business.m4a", "{contact_name}_{date}_{source}_{direction}")
        assertEquals("${stamp}_WhatsApp Business.m4a", bare.name)
    }

    @Test
    fun `T2 every template or label that cannot carry an app call keeps the fixed name byte for byte, with its reason`() {
        val longCaller = "${stamp}_voip-Signal_" + "Dana".repeat(60) + ".ogg"
        val cases = listOf(
            Triple(legacy, "{date}_{direction}_{contact_name}", AppCallPublishName.Reason.NO_SOURCE),
            Triple(legacy, "{day}_{time}_{source}_{contact_name}", AppCallPublishName.Reason.NO_DATE),
            Triple(legacy, HONOR_DIALER_TEMPLATE, AppCallPublishName.Reason.HONOR),
            Triple(legacy, "{date}_{source}_{unknown}", AppCallPublishName.Reason.INVALID),
            Triple("${stamp}_voip_Dana.ogg", "{date}_{source}_{contact_name}", AppCallPublishName.Reason.LABEL),
            Triple("${stamp}_voip-phone_Dana.ogg", "{date}_{source}_{contact_name}", AppCallPublishName.Reason.LABEL),
            Triple("${stamp}_voip-:*?_Dana.ogg", "{date}_{source}_{contact_name}", AppCallPublishName.Reason.LABEL),
            Triple(longCaller, "{date}_{source}_{contact_name}", AppCallPublishName.Reason.LENGTH),
        )
        cases.forEach { (name, template, reason) ->
            val r = AppCallPublishName.resolve(name, template)
            assertEquals("$template: the fixed name", name, r.name)
            assertEquals("$template: the reason", reason, r.reason)
            assertNull(r.label)
        }
    }

    @Test
    fun `what was learned late is filled in before the template is applied`() {
        val legacy = VoipLateCaller.finalName("${stamp}_voip.ogg", "Telegram", "Dana", "in")
        assertEquals("${stamp}_Telegram_in_Dana.ogg", AppCallPublishName.resolve(legacy, "{date}_{source}_{direction}_{contact_name}").name)
    }
}
