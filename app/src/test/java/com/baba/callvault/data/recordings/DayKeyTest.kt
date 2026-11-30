/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.net.Uri
import com.baba.callvault.testing.IsolatedDbRule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G11 design note §3.1 (M2): [RecordingsRepository.dayKey] moved to java.time; in a fixed zone its text is the old one's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DayKeyTest {
    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val savedZone = TimeZone.getDefault()

    @Before fun fixZone() = TimeZone.setDefault(TimeZone.getTimeZone("Asia/Jerusalem"))
    @After fun restoreZone() = TimeZone.setDefault(savedZone)

    private fun item(displayDate: String?, lastModified: Long) = RecordingsRepository.RecordingItem(
        uri = Uri.parse("content://test/x"), displayName = "x.ogg", sizeBytes = 1, lastModified = lastModified,
        direction = null, displayDate = displayDate, startedAtMillis = null, number = null,
    )

    @Test fun `the day text equals the old formatter's over ten thousand dates, from the name and from the file time`() {
        val old = SimpleDateFormat("MMM d, yyyy", Locale.US)
        val parse = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        for (i in 0 until 10_000) {
            val millis = 946_684_800_000L + i * 86_400_000L * 2 + (i % 24) * 3_600_000L
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
            assertEquals(date, old.format(parse.parse(date.substringBefore(' '))!!), RecordingsRepository.dayKey(item(date, 0L)))
            assertEquals(date, old.format(Date(millis)), RecordingsRepository.dayKey(item(null, millis)))
        }
    }

    @Test fun `an unreadable date falls back to the file time`() {
        assertEquals("Jan 1, 1970", RecordingsRepository.dayKey(item("2026-13-45 10:00", 0L)))
    }

    @Test fun `the file time follows the zone in force at the call, not the one at class load`() {
        val lateEvening = 1_767_304_800_000L // 2026-01-01 22:00 UTC
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val inUtc = RecordingsRepository.dayKey(item(null, lateEvening))
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        val inTokyo = RecordingsRepository.dayKey(item(null, lateEvening))

        assertEquals("Jan 1, 2026", inUtc)
        assertEquals("Jan 2, 2026", inTokyo)
    }
}
