/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Notification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G13 §2.3: the recording notifications are public on the lock screen, so they must name no person. Every one is built with
 * a number in the call's metadata; its title, text, sub text, ticker, extras and button labels must hold neither the number
 * nor any name or file. The app's label ("WhatsApp") and the home or abroad word are allowed: they identify no person.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LockScreenTextGuardTest {

    private fun shown(n: Notification): List<String> {
        val e = n.extras
        val keys = listOf(
            Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_INFO_TEXT, Notification.EXTRA_SUMMARY_TEXT, Notification.EXTRA_TITLE_BIG,
        )
        val lines = keys.mapNotNull { e.getCharSequence(it)?.toString() } +
            (e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it.toString() } ?: emptyList()) +
            listOfNotNull(n.tickerText?.toString()) + n.actions.map { it.title.toString() }
        return lines
    }

    @Test
    fun `no recording notification shows a number, a name or a file`() {
        LockScreenNoticeProbe.all().forEach { n ->
            assertEquals(Notification.VISIBILITY_PUBLIC, n.visibility)
            val text = shown(n)
            assertTrue("something is shown", text.isNotEmpty())
            text.forEach {
                assertFalse(it, it.contains("972") || it.contains("0521234567") || it.contains("521234567"))
                assertFalse(it, it.contains("Alice") || it.contains("Cohen"))
                assertFalse(it, it.contains(".m4a") || it.contains(".ogg"))
            }
        }
    }

    @Test
    fun `the app call notice names the app and nobody else`() {
        val text = shown(VoipRecordingNotification.build(LockScreenNoticeProbe.app, "WhatsApp", 2, paused = false, heldForCall = false))
        assertTrue(text.any { it.contains("WhatsApp") })
        text.forEach { assertFalse(it, it.contains("Alice")) }
    }
}
