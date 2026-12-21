/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #689 r1 L1: an effect that failed stays failed for its player, but is a problem only while the level wants it.
 * Session 0 is refused before any platform effect is made, so no audio effect is constructed here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidPlaybackEffectsTest {

    @Test
    fun `a failed boost is no longer a problem once the level is back to normal`() {
        val effects = AndroidPlaybackEffects(sessionId = 0)

        assertEquals(listOf(PlaybackEffects.Kind.BOOST), effects.apply(PlaybackLevel(120, false)).map { it.kind })
        assertEquals(emptyList<PlaybackEffects.EffectProblem>(), effects.apply(PlaybackLevel.NORMAL))
    }

    @Test
    fun `a failed even out is no longer a problem once the switch is off`() {
        val effects = AndroidPlaybackEffects(sessionId = 0)

        assertEquals(listOf(PlaybackEffects.Kind.EVEN_OUT), effects.apply(PlaybackLevel(100, true)).map { it.kind })
        assertEquals(emptyList<PlaybackEffects.EffectProblem>(), effects.apply(PlaybackLevel.NORMAL))
    }

    @Test
    fun `a level below normal makes no effect, so a session-less player has no problem`() {
        val effects = AndroidPlaybackEffects(sessionId = 0)

        assertEquals(emptyList<PlaybackEffects.EffectProblem>(), effects.apply(PlaybackLevel(50, false)))
        assertEquals(emptyList<PlaybackEffects.EffectProblem>(), effects.apply(PlaybackLevel(0, false)))
    }

    @Test
    fun `even out below normal still asks for its effect`() {
        val effects = AndroidPlaybackEffects(sessionId = 0)

        assertEquals(listOf(PlaybackEffects.Kind.EVEN_OUT), effects.apply(PlaybackLevel(50, true)).map { it.kind })
    }

    @Test
    fun `even out above normal carries the boost itself, so no LoudnessEnhancer is asked for`() {
        val effects = AndroidPlaybackEffects(sessionId = 0)

        assertEquals(listOf(PlaybackEffects.Kind.EVEN_OUT), effects.apply(PlaybackLevel(150, true)).map { it.kind })
        assertEquals(listOf(PlaybackEffects.Kind.BOOST), effects.apply(PlaybackLevel(150, false)).map { it.kind })
    }
}
