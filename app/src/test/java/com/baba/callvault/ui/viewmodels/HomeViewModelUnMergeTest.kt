/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.merge.MergeFailure
import com.baba.callvault.data.merge.MergeService
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.ViewModelScopes
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BabApps #582 through the real [HomeViewModel]: an un-merge belongs to the process. When the screen's ViewModel is gone before the run ends, the
 * person is still told how it ended (a toast with the dialog's own words, and one always-on line); when it is still there, the dialog is told.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeViewModelUnMergeTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val selected = com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem(
        android.net.Uri.parse("content://test/j"),"merged.m4a",100L,1L,null,null,null,number=null)
    private val lines = CopyOnWriteArrayList<String>()
    private var vm: HomeViewModel? = null

    @Before
    fun setUp() {
        workManager.start(androidx.work.Configuration.Builder().setExecutor { }.build())
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking { CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE) }
        mockkObject(MergeService, CallEndLog)
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
    }

    @After
    fun tearDown() {
        ViewModelScopes.end(vm)
        unmockkAll()
        Dispatchers.resetMain()
    }

    private fun until(cond: () -> Boolean) = runBlocking {
        withTimeout(30_000) { while (true) { ShadowLooper.idleMainLooper(); if (cond()) return@withTimeout; delay(20) } }
    }

    @Test
    fun `a ViewModel cleared mid-run still tells the person how the un-merge ended`() {
        val model = HomeViewModel(app).also { vm = it }
        val running = java.util.concurrent.CountDownLatch(1)
        coEvery { MergeService.unMerge(any(), any(), any()) } coAnswers {
            running.countDown()
            model.viewModelScope.cancel() // the screen goes away while the work runs
            MergeService.Outcome.Failed(MergeFailure.SAVE_FAILED)
        }
        var told: MergeFailure? = null
        var doneCalls = 0

        model.unMerge(selected, onDone = { told = it; doneCalls++ })

        until { ShadowToast.getTextOfLatestToast() != null }
        assertEquals(com.baba.callvault.ui.common.creationFailure(app, MergeFailure.SAVE_FAILED, true), ShadowToast.getTextOfLatestToast())
        assertTrue("the always-on line says the screen was closed: $lines", lines.any { it.contains("screen was closed") && it.contains("ok=false") })
        assertEquals("the dead screen's dialog is not called", 0, doneCalls)
        assertNull(told)
    }

    @Test
    fun `a ViewModel that is still there gets the result and no toast`() {
        val model = HomeViewModel(app).also { vm = it }
        coEvery { MergeService.unMerge(any(), any(), any()) } returns MergeService.Outcome.UnMerged(2)
        var told: MergeFailure? = MergeFailure.NEEDS_TWO
        var doneCalls = 0

        model.unMerge(selected, onDone = { told = it; doneCalls++ })

        until { doneCalls > 0 }
        assertNull(told)
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(lines.none { it.contains("screen was closed") })
    }

    @Test
    fun `leaving the screen does not stop the work`() {
        val model = HomeViewModel(app).also { vm = it }
        var finished = false
        coEvery { MergeService.unMerge(any(), any(), any()) } coAnswers {
            model.viewModelScope.cancel()
            delay(50) // a suspension after the cancel: the work is not the screen's, so it goes on
            finished = true
            MergeService.Outcome.UnMerged(2)
        }

        model.unMerge(selected, onDone = { })

        until { finished }
        assertNull(ShadowToast.getTextOfLatestToast())
    }
}
