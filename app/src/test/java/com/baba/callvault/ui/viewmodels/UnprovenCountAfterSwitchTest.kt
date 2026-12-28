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
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.settings.SettingsImportPlan
import com.baba.callvault.system.storage.RetentionScheduler
import com.baba.callvault.system.storage.StorageUsage
import com.baba.callvault.system.storage.StorageUsageReader
import com.baba.callvault.system.storage.StorageUsageText
import com.baba.callvault.system.storage.UnprovenKept
import com.baba.callvault.system.storage.UnprovenSwitchRefresh
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #599: the storage line's "files CallVault can't prove it made" count never shows the value from before the clean-up was
 * turned off, whichever way it is turned back on (the Settings screen, the space limit alone, a settings import). Driven through the
 * real Settings actions, the real import steps and the real [RetentionScheduler] on a test WorkManager; the line is read through
 * [StorageUsageReader] as the screen reads it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenCountAfterSwitchTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(context)
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        context.getSharedPreferences("cv_retention_scheduler", Context.MODE_PRIVATE).edit().clear().commit()
        RecordingDatabase.get(context).recordingDao().upsert(
            RecordingEntry("a.ogg", localUri = "content://x/a.ogg", localSizeBytes = 100L, lastModified = 5L, origin = RecordingOrigin.FOUND),
        )
        prefs.setRetentionLocalDays(30)
        RetentionScheduler.apply(context)
        withTimeout(WAIT_MS) { UnprovenSwitchRefresh.awaitSwitchRefresh() }
        // What an older sweep left: 5 files, before the user turned the clean-up off.
        UnprovenKept.record(context, 5, 500L)
        viewModel = SettingsViewModel(ApplicationProvider.getApplicationContext<Application>())
    }

    @After
    fun tearDown() {
        unmockkAll()
        prefs.setRetentionLocalDays(0); prefs.setRetentionDriveDays(0); prefs.setStorageCapBytes(0L)
    }

    /** The storage line as the screen reads it, right now, with no wait of the test's own. */
    private fun shownLines(): List<String> = runBlocking {
        withTimeout(WAIT_MS) {
            val usage = StorageUsageReader.read(
                context, localUsage = { RecordingDatabase.get(context).recordingDao().localUsage() }, waitingBytes = { 0L },
                free = { StorageUsage.Free.Unknown }, movePending = { null }, log = {},
            )!!
            StorageUsageText.lines(context, usage)
        }
    }

    private fun assertTodaysCount(lines: List<String>) {
        assertTrue(lines.toString(), lines.any { it.startsWith("1 file in your recording folders is kept") })
        assertTrue(lines.toString(), lines.none { it.startsWith("5 files") })
    }

    private fun assertNoCount(lines: List<String>) = assertTrue(lines.toString(), lines.none { it.contains("can't prove it made") })

    /** A settings import as the Settings screen applies it: the plan, then the replayed effects (SettingsViewModel.applyImportPlan). */
    private fun import(json: String) = runBlocking {
        val before = SettingsReconcile.ImportBefore.read(prefs)
        SettingsImportPlan.applyPinned(prefs, SettingsImportPlan.build(json, prefs.currentSettings()), emptySet())
        withTimeout(WAIT_MS) { SettingsReconcile.afterImport(before, SettingsReconcile.effectsFor(context)).join() }
    }

    @Test
    fun `turning retention off and on again on the screen shows today's count, not the one from before it was off`() {
        viewModel.setRetentionLocalDays(0)
        assertNoCount(shownLines())
        viewModel.setRetentionLocalDays(30)

        assertTodaysCount(shownLines())
    }

    @Test
    fun `turning the clean-up back on through the space limit alone shows today's count`() {
        viewModel.setRetentionLocalDays(0)
        viewModel.setStorageCapBytes(1L shl 30)

        assertTodaysCount(shownLines())
    }

    @Test
    fun `turning the clean-up off and back on through a settings import shows today's count`() {
        val on = prefs.exportToJson()
        prefs.setRetentionLocalDays(0)
        val off = prefs.exportToJson()
        prefs.setRetentionLocalDays(30)

        import(off)
        assertNoCount(shownLines())
        import(on)

        assertTodaysCount(shownLines())
    }

    @Test
    fun `turned off on an older build, a count that cannot be refreshed at re-enable shows nothing, never the old one`() {
        // An older build turned it off without writing 0: the schedule state is gone, the old count is still stored.
        prefs.setRetentionLocalDays(0)
        context.getSharedPreferences("cv_retention_scheduler", Context.MODE_PRIVATE).edit().clear().commit()
        mockkObject(RecordingCatalog)
        coEvery { RecordingCatalog.allOrNull(any()) } returns null

        viewModel.setRetentionLocalDays(30)

        assertNoCount(shownLines())
    }

    @Test
    fun `a quick off and on with a slow catalogue read shows today's count on the first read, the newest setting wins`() {
        mockkObject(RecordingCatalog)
        // Slow, and no merges (the catalogue here has none): a fixed answer; callOriginal after a delay left the count unwritten (r2 job 1).
        coEvery { RecordingCatalog.mergedNamesOrNull(any()) } coAnswers { delay(SLOW_READ_MS); emptySet() }

        viewModel.setRetentionLocalDays(0)
        viewModel.setRetentionLocalDays(30)

        assertTodaysCount(shownLines())
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val SLOW_READ_MS = 400L
    }
}
