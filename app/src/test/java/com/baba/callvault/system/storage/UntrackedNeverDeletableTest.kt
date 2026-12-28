/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.UntrackedRecordings
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #157: production [UntrackedRecordings.find] never hands the sweep a deletable device or Drive item. A file with no catalogue
 * row has no origin, so nothing proves CallVault wrote it: it is only ever listed as left alone, whatever its name or age.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UntrackedNeverDeletableTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)

    @After
    fun tearDown() {
        unmockkAll()
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
    }

    private fun item(name: String) = RecordingItem(
        uri = Uri.parse("content://x/$name"), displayName = name, sizeBytes = 10L, lastModified = 1L,
        direction = null, displayDate = null, startedAtMillis = 1L, number = null,
    )

    @Test
    fun `find lists rowless files in both folders as left alone and never as deletable`(): Unit = runBlocking {
        prefs.setRecordingFolderUri(Uri.parse("content://tree/device"))
        prefs.setDriveFolderUri(Uri.parse("content://tree/drive"))
        val builtIn = "20240101_101010.000+0200_in_0501111111.ogg"
        mockkObject(RecordingsRepository)
        every { RecordingsRepository.enumerateFolderOrNull(any(), any()) } returns listOf(item(builtIn), item("audio_2024-03-05_14-22-10.ogg"))

        val found = UntrackedRecordings.find(context)

        assertEquals(emptyList<RecordingItem>(), found.device)
        assertEquals(emptyList<RecordingItem>(), found.drive)
        assertEquals(0, found.total)
        assertEquals("two files in each folder are left alone", 4, found.leftAlone.size)
    }
}
