/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.net.Uri
import com.baba.callvault.system.storage.SavedCallSteps
import com.baba.callvault.system.storage.SavedCallStepsTableTest
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The G02-E2 rebase review, Notes A and B: a repaired 2.5.1 copy goes through the after-save step with its length stored (the
 * library shows its duration) and WITHOUT a second details-file route (copySidecars already put the .json into every folder, so no
 * "name (1).json" in Drive). Built by the real [OriginalRepairEnv.repairedCopySaved] and run through the real [SavedCallSteps].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepairedCopyAfterSaveTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @Test
    fun `a repaired copy stores its length and never routes its details file a second time`() = runBlocking {
        val steps = SavedCallStepsTableTest.RecordingSteps()
        SavedCallSteps.afterSaved(OriginalRepairEnv.repairedCopySaved("20251101_100000.000+0200_in (repaired).m4a", Uri.parse("content://x/1"), "audio/mp4"), steps)
        assertEquals(listOf("transcribe", "waveform", "length", "route"), steps.calls)
    }

}
