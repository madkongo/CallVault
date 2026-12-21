/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.media.audiofx.DynamicsProcessing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EvenOutConfigTest {

    @Test
    fun `even out asks for the frequency variant, the only one Android's effect can create`() {
        val config = EvenOutConfig.build()

        assertEquals(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, config.variant)
        assertEquals(2, config.channelCount)
    }
}
