/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G16 §2.1 (L1, H-3): the rescue and G02-E's repair go through the one after-save step; a catalogued caller gets no second upsert. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RescueUsesSavedStepsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()

    @After fun restore() { CutOffRescueWorker.stepsFor = CutOffRescueWorker.defaultStepsFor }

    @Test
    fun `the rescue writes its one catalog row, then the after-save step with the route last`() = runBlocking {
        val steps = SavedCallStepsTableTest.RecordingSteps()
        CutOffRescueWorker.stepsFor = { steps }
        CutOffRescueWorker.afterPublished(context, "20260928_143000.123+0300_rescued.ogg", Uri.parse("content://x/1"), "audio/ogg", 10L, 1L, 2L)
        assertEquals(true, RecordingCatalog.contains(context, "20260928_143000.123+0300_rescued.ogg"))
        assertEquals(listOf("sidecar", "transcribe", "waveform", "length", "health", "route"), steps.calls)
        assertTrue(steps.lines.single { it.startsWith("saved-steps:") }.contains("kind=CUT_OFF"))
    }

    @Test
    fun `afterPublished(catalogued = true) writes no catalog row of its own`() = runBlocking {
        val steps = SavedCallStepsTableTest.RecordingSteps()
        CutOffRescueWorker.stepsFor = { steps }
        CutOffRescueWorker.afterPublished(
            context, "20260928_143000.123+0300_repaired.m4a", Uri.parse("content://x/2"), "audio/mp4", 10L, 1L, 2L,
            catalogued = true, kind = SavedCallSteps.Kind.REPAIRED,
        )
        assertFalse(RecordingCatalog.contains(context, "20260928_143000.123+0300_repaired.m4a") == true)
        assertTrue(steps.lines.single { it.startsWith("saved-steps:") }.contains("kind=REPAIRED"))
        assertFalse("no raw name", steps.lines.any { it.contains("repaired.m4a") && !it.startsWith("saved-steps: 20260928") })
    }
}
