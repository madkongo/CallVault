/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.phone.MakerBackgroundScreens
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pre-release LOW 231 (G08-C): a refresh that was already reading the store when the user answered cannot bring the tip back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MakerStepsAnswerRaceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val read = MakerStepsViewModel.Tip(MakerBackgroundScreens.MakerScreen(android.content.Intent(), "Autostart"), show = true)

    @Test
    fun `a read that finishes after Not now stays hidden`() {
        val model = MakerStepsViewModel(app)
        assertTrue("before an answer the read shows", model.settle(read).show)

        model.notNow()

        assertFalse(model.settle(read).show)
        assertFalse(model.tip.value.show)
    }

    @Test
    fun `a read that finishes after Done stays hidden`() {
        val model = MakerStepsViewModel(app)
        model.done()
        assertFalse(model.settle(read).show)
    }
}
