/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.testing.IsolatedDbRule
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every recording date is worded by the locale formatter, never the ISO text (O2, BabApps #441 comment 2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingWhenTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val saved = Locale.getDefault()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After fun restore() = Locale.setDefault(saved)

    private fun item(started: Long?, modified: Long, iso: String?) = RecordingItem(
        uri = Uri.parse("content://recordings/a.ogg"), displayName = "a.ogg", sizeBytes = 0L, lastModified = modified,
        direction = null, displayDate = iso, startedAtMillis = started, number = null, contactName = null,
    )

    @Test fun the_call_start_wins_over_the_file_time() {
        assertEquals(1_000L, RecordingWhen.millisOf(1_000L, 2_000L))
    }

    @Test fun the_file_time_stands_in_when_the_name_gave_no_start() {
        assertEquals(2_000L, RecordingWhen.millisOf(null, 2_000L))
    }

    @Test fun no_start_and_no_file_time_is_no_millis() {
        assertNull(RecordingWhen.millisOf(null, 0L))
    }

    @Test fun a_dated_recording_is_not_worded_as_iso() {
        Locale.setDefault(Locale.US)
        val text = RecordingWhen.label(context, item(1_786_000_000_000L, 0L, "2026-08-06 10:00"))!!
        assertNotEquals("2026-08-06 10:00", text)
    }

    @Test fun the_wording_follows_the_language() {
        val millis = 1_786_000_000_000L
        Locale.setDefault(Locale.US)
        val english = RecordingWhen.label(context, item(millis, 0L, null))
        Locale.setDefault(Locale.GERMANY)
        val german = RecordingWhen.label(context, item(millis, 0L, null))
        assertNotEquals(english, german)
    }

    @Test fun the_iso_text_is_the_last_resort() {
        assertEquals("2026-08-06 10:00", RecordingWhen.label(context, item(null, 0L, "2026-08-06 10:00")))
    }
}
