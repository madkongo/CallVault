/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.RetentionScheduler
import com.baba.callvault.system.storage.StorageUsage
import com.baba.callvault.system.storage.StorageUsageReader
import com.baba.callvault.system.storage.StorageUsageText
import com.baba.callvault.system.storage.UnprovenKept
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #599: the storage line's "files CallVault can't prove it made" count must not show the value from before retention was
 * turned off once it is turned back on. Turning the clean-up off writes 0; turning it on counts the catalogue at once.
 * Driven through the Settings actions the screen calls; only the schedule (WorkManager) is stubbed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenCountAfterSwitchTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp(): Unit = runBlocking {
        mockkObject(RetentionScheduler)
        every { RetentionScheduler.apply(any(), any()) } just runs
        AppPreferences(context).setRetentionLocalDays(30)
        RecordingDatabase.get(context).recordingDao().upsert(
            RecordingEntry("a.ogg", localUri = "content://x/a.ogg", localSizeBytes = 100L, lastModified = 5L, origin = RecordingOrigin.FOUND),
        )
        // What an older sweep left: 5 files, before the user turned the clean-up off.
        UnprovenKept.record(context, 5, 500L)
        viewModel = SettingsViewModel(ApplicationProvider.getApplicationContext<Application>())
    }

    @After
    fun tearDown() {
        unmockkAll()
        val prefs = AppPreferences(context)
        prefs.setRetentionLocalDays(0); prefs.setRetentionDriveDays(0); prefs.setStorageCapBytes(0L)
    }

    private fun settle() = runBlocking { withTimeout(10_000L) { viewModel.unprovenRefresh?.join() } }

    private fun shown(): StorageUsage = runBlocking {
        StorageUsageReader.read(
            context, localUsage = { RecordingDatabase.get(context).recordingDao().localUsage() }, waitingBytes = { 0L },
            free = { StorageUsage.Free.Unknown }, movePending = { null }, log = {},
        )!!
    }

    @Test
    fun `turning retention off and on again shows today's count, not the one from before it was off`() {
        viewModel.setRetentionLocalDays(0); settle()
        viewModel.setRetentionLocalDays(30); settle()

        val usage = shown()
        assertEquals(1, usage.unprovenKept?.files)
        val lines = StorageUsageText.lines(context, usage)
        assertTrue(lines.toString(), lines.any { it.startsWith("1 file in your recording folders is kept") })
        assertTrue(lines.toString(), lines.none { it.startsWith("5 files") })
    }

    @Test
    fun `a count that cannot be refreshed at re-enable shows nothing, never the count from before it was off`() {
        viewModel.setRetentionLocalDays(0); settle()
        mockkObject(RecordingCatalog)
        coEvery { RecordingCatalog.allOrNull(any()) } returns null
        viewModel.setRetentionLocalDays(30); settle()

        val lines = StorageUsageText.lines(context, shown())
        assertTrue(lines.toString(), lines.none { it.contains("can't prove it made") })
    }

    @Test
    fun `the storage line is told to read again once the count is refreshed`() {
        viewModel.setRetentionLocalDays(0); settle()
        val before = viewModel.updateTrigger.value
        viewModel.setRetentionLocalDays(30); settle()

        assertEquals("one bump for the setting, one once the count is written", before + 2, viewModel.updateTrigger.value)
    }
}
