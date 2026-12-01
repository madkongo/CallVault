/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-019 (design W3-G07 §4.1, H4): the lock-screen words state the block and never what happens after the unlock. One string serves every
 * mode and network state, so a promise in it would be false in some of them (off Wi-Fi, Shizuku not started, a refused bring-up).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LockedNoticeWordsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val promises = listOf("again", "will", "keeps", "resume", "automatically", "as soon as", "once you unlock", "after you unlock", "then")

    @Test fun `the locked notice says only that CallVault cannot record until the unlock`() {
        val title = app.getString(R.string.g04e_notif_locked_title).lowercase()
        val text = app.getString(R.string.g04e_notif_locked_text).lowercase()
        promises.forEach { assertFalse("the lock-screen title promises '$it': $title", Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(title)) }
        promises.forEach { assertFalse("the lock-screen text promises '$it': $text", Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(text)) }
        assertTrue(text, text.contains("until you unlock"))
    }

    @Test fun `the missed-calls text states a fact about the past, never a promise`() {
        listOf(1, 2, 200).forEach { n ->
            val text = app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, n, "$n").lowercase()
            promises.forEach { assertFalse("the missed-calls text promises '$it': $text", Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(text)) }
            assertTrue(text, text.contains("$n"))
        }
    }

    @Test fun `a capped count reads n plus`() {
        val text = app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, 200, "200+")
        assertTrue(text, text.contains("200+"))
    }
}
