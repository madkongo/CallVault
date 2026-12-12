/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy.Effective
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The one explanation line at the top of the screen (instead of the same sentence on every row), and each row's "Decided in". Built
 * from the setting the unanswered check really uses, so the words cannot say something the check does not do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaitlistExplainTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hour = 3_600_000L
    private val minute = 60_000L

    @Test
    fun `the line follows the timeout setting`() {
        assertEquals(WaitExplain.Keep(24), WaitlistTiming.explain(Effective(AfterCallUnanswered.KEEP, 24), frozen = false))
        assertEquals(WaitExplain.Delete(6), WaitlistTiming.explain(Effective(AfterCallUnanswered.DELETE_AFTER_24H, 6), frozen = false))
        assertEquals(WaitExplain.Waits, WaitlistTiming.explain(Effective(AfterCallUnanswered.WAIT, 168), frozen = false))
        assertEquals("frozen: nothing is decided unasked", WaitExplain.Frozen, WaitlistTiming.explain(Effective(AfterCallUnanswered.DELETE_AFTER_24H, 6), frozen = true))
    }

    @Test
    fun `the words name the outcome and the real period`() {
        val keep = WaitlistText.explanation(context, WaitExplain.Keep(24))
        assertTrue(keep, keep.contains("kept") && keep.contains("24 hours"))
        val delete = WaitlistText.explanation(context, WaitExplain.Delete(6))
        assertTrue(delete, delete.contains("deleted") && delete.contains("6 hours"))
        val delete3d = WaitlistText.explanation(context, WaitExplain.Delete(72))
        assertTrue(delete3d, delete3d.contains("3 days"))
        val waits = WaitlistText.explanation(context, WaitExplain.Waits)
        assertTrue(waits, waits.contains("until you decide") && !waits.contains("deleted"))
        val frozen = WaitlistText.explanation(context, WaitExplain.Frozen)
        assertTrue(frozen, frozen.contains("paused") && !frozen.contains("24 hours"))
    }

    @Test
    fun `keep counts from the call, delete from the first showing or a later stricter setting`() {
        val asked = 1_000 * hour
        val keep = Effective(AfterCallUnanswered.KEEP, 24)
        assertEquals(asked + 24 * hour, WaitlistTiming.decideAtMs(keep, frozen = false, askedAt = asked, shownAt = 0, shownHwm = 0, sinceMs = 0, now = asked + hour))
        val delete = Effective(AfterCallUnanswered.DELETE_AFTER_24H, 6)
        val shown = asked + 2 * hour
        assertEquals(shown + 6 * hour, WaitlistTiming.decideAtMs(delete, false, asked, shown, 0, 0, now = shown + hour))
        assertEquals("a later stricter setting starts the count", shown + 3 * hour + 6 * hour, WaitlistTiming.decideAtMs(delete, false, asked, shown, 0, shown + 3 * hour, now = shown + 4 * hour))
        assertEquals("never shown: the check keeps it at its usual time", asked + 6 * hour, WaitlistTiming.decideAtMs(delete, false, asked, 0, 0, 0, now = asked + hour))
        assertNull("keep asking never decides", WaitlistTiming.decideAtMs(Effective(AfterCallUnanswered.WAIT, 168), false, asked, shown, 0, 0, shown))
        assertNull("frozen never decides", WaitlistTiming.decideAtMs(delete, true, asked, shown, 0, 0, shown))
    }

    @Test
    fun `time left reads in minutes, hours or days`() {
        assertEquals(WaitLeft.Waits, WaitlistTiming.left(decideAtMs = null, now = 0))
        assertEquals(WaitLeft.Soon, WaitlistTiming.left(100, now = 100))
        assertEquals(WaitLeft.Minutes(1), WaitlistTiming.left(30_000, now = 0))
        assertEquals(WaitLeft.Minutes(40), WaitlistTiming.left(40 * minute, now = 0))
        assertEquals(WaitLeft.Hours(1), WaitlistTiming.left(60 * minute, now = 0))
        assertEquals(WaitLeft.Hours(23), WaitlistTiming.left(23 * hour + 59 * minute, now = 0))
        assertEquals(WaitLeft.Hours(47), WaitlistTiming.left(47 * hour, now = 0))
        assertEquals(WaitLeft.Days(3), WaitlistTiming.left(72 * hour, now = 0))
        assertEquals("Decided in 23 h", WaitlistText.left(context, WaitLeft.Hours(23)))
        assertEquals("Decided in 40 min", WaitlistText.left(context, WaitLeft.Minutes(40)))
    }
}
