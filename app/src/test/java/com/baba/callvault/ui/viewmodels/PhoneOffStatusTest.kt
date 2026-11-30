/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.ReadinessNoticeText
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.viewmodels.HomeViewModel.HomeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G08-A1 (design W3-G08 §2.2 and §3.2): ONE sentence for the lost Phone permission on 4720 and on the Home card, and the card's place in
 * the order: a down recorder and the microphone toggle first, then the phone permission, then the battery card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneOffStatusTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun pick(
        down: HomeStatus? = null, mic: HomeStatus? = null, phone: HomeStatus? = null, battery: HomeStatus? = null, stuck: Boolean = false,
    ) = HomeViewModel.pickConfiguredStatus({ down }, { battery }, { stuck }, micOff = { mic }, phoneOff = { phone })

    @Test fun `the phone card comes after a down recorder and the microphone card`() {
        assertEquals(HomeStatus.NEEDS_WIFI, pick(down = HomeStatus.NEEDS_WIFI, phone = HomeStatus.PHONE_PERMISSION_OFF))
        assertEquals(HomeStatus.MIC_OFF, pick(mic = HomeStatus.MIC_OFF, phone = HomeStatus.PHONE_PERMISSION_OFF))
    }

    @Test fun `the phone card comes before the battery card and the stuck card`() {
        assertEquals(HomeStatus.PHONE_PERMISSION_OFF, pick(phone = HomeStatus.PHONE_PERMISSION_OFF, battery = HomeStatus.BATTERY_EXEMPTION_ADVISED))
        assertEquals(HomeStatus.PHONE_PERMISSION_OFF, pick(phone = HomeStatus.PHONE_PERMISSION_OFF, stuck = true))
    }

    @Test fun `ready stays ready when nothing is off and the battery card is reachable`() {
        assertEquals(HomeStatus.READY, pick())
        assertEquals(HomeStatus.BATTERY_EXEMPTION_ADVISED, pick(battery = HomeStatus.BATTERY_EXEMPTION_ADVISED))
    }

    @Test fun `the phone card is not ready so the amber risk card is hidden only while it shows`() =
        assertFalse(HomeStatus.PHONE_PERMISSION_OFF.isReady)

    @Test fun `the card and the notification say one sentence`() {
        assertEquals(R.string.notif_readiness_phone_off_title, HomeStatus.PHONE_PERMISSION_OFF.titleResId)
        assertEquals(ReadinessNoticeText.title(ReadinessNotice.PHONE_PERMISSION_OFF), HomeStatus.PHONE_PERMISSION_OFF.titleResId)
        assertEquals(ReadinessNoticeText.text(ReadinessNotice.PHONE_PERMISSION_OFF), HomeStatus.PHONE_PERMISSION_OFF.suggestionResId)
        assertEquals(
            context.getString(ReadinessNoticeText.text(ReadinessNotice.PHONE_PERMISSION_OFF)),
            context.getString(HomeStatus.PHONE_PERMISSION_OFF.suggestionResId),
        )
    }

    @Test fun `the sentence says what is true and what to do and never promises app calls`() {
        val title = context.getString(R.string.notif_readiness_phone_off_title)
        val text = context.getString(R.string.notif_readiness_phone_off_text)
        assertEquals("Phone calls aren't being recorded", title.replace('’', '\''))
        assertTrue(text, text.contains("Phone permission is off") && text.contains("app settings"))
        assertFalse(text, text.contains("App calls are still recorded"))
    }

    @Test fun `the notice reaches Home only through its own lambda`() =
        assertEquals(null, HomeViewModel.statusForNotice(ReadinessNotice.PHONE_PERMISSION_OFF))
}
