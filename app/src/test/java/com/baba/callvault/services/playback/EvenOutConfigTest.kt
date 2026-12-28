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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EvenOutConfigTest {

    private val tolerance = 0.01f

    @Test
    fun `even out asks for the frequency variant, the only one Android's effect can create`() {
        val config = EvenOutConfig.build()

        assertEquals(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, config.variant)
    }

    @Test
    fun `the volume level is the compressor's output gain, on top of its makeup gain`() {
        val makeup = EvenOutConfig.MAKEUP_DB

        assertEquals(makeup, EvenOutConfig.postGainDb(PlaybackLevel(100, true)), tolerance)
        assertEquals(makeup + 15.85f, EvenOutConfig.postGainDb(PlaybackLevel(200, true)), tolerance)
        assertEquals(makeup - 12.04f, EvenOutConfig.postGainDb(PlaybackLevel(50, true)), tolerance)
    }

    @Test
    fun `the built config carries the level's gain on every channel's band`() {
        val config = EvenOutConfig.build(EvenOutConfig.postGainDb(PlaybackLevel(150, true)))

        for (channel in 0 until 2) {
            assertEquals(EvenOutConfig.MAKEUP_DB + 9.27f, config.getMbcBandByChannelIndex(channel, 0).postGain, tolerance)
        }
        assertEquals(EvenOutConfig.MAKEUP_DB, EvenOutConfig.band().postGain, tolerance)
    }
}
