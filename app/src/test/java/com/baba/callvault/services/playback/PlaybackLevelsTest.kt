/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #689: a recording's playback level is kept by name, normal keeps nothing, and a bad value plays at normal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackLevelsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("cv_playback_levels", Context.MODE_PRIVATE)

    @Before
    fun setUp() = PlaybackLevels.clearForTest(context)

    @After
    fun tearDown() = PlaybackLevels.clearForTest(context)

    @Test
    fun `a saved level comes back for its recording only`() {
        PlaybackLevels.set(context, "a.ogg", PlaybackLevel.of(120, true))

        assertEquals(PlaybackLevel(120, true), PlaybackLevels.get(context, "a.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "b.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, null))
    }

    @Test
    fun `setting normal keeps no key`() {
        PlaybackLevels.set(context, "a.ogg", PlaybackLevel.of(50, false))
        PlaybackLevels.set(context, "a.ogg", PlaybackLevel.NORMAL)

        assertFalse(prefs.contains("a.ogg"))
    }

    @Test
    fun `an unreadable value plays at normal and is removed`() {
        prefs.edit().putString("a.ogg", "loud").commit()
        prefs.edit().putString("b.ogg", "500|1").commit()

        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "a.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "b.ogg"))
        assertFalse(prefs.contains("a.ogg"))
        assertFalse(prefs.contains("b.ogg"))
    }

    @Test
    fun `a value of another type plays at normal`() {
        prefs.edit().putInt("a.ogg", 3).commit()

        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "a.ogg"))
    }

    @Test
    fun `the volume is held inside 0 to 200 and snapped to steps of 10`() {
        assertEquals(200, PlaybackLevel.of(500, false).volumePercent)
        assertEquals(0, PlaybackLevel.of(-20, false).volumePercent)
        assertEquals(120, PlaybackLevel.of(117, false).volumePercent)
    }

    @Test
    fun `100 percent is normal and 0 percent is silent`() {
        assertEquals(100, PlaybackLevel.NORMAL.volumePercent)
        assertTrue(PlaybackLevel(100, false).isNormal)
        assertFalse(PlaybackLevel(0, false).isNormal)
        assertFalse(PlaybackLevel(100, true).isNormal)
        assertEquals(0f, PlaybackLevel(0, false).playerVolume, 0f)
    }

    @Test
    fun `below normal the player volume is the square of the share, at and above normal it is 1`() {
        assertEquals(0.25f, PlaybackLevel(50, false).playerVolume, 1e-6f)
        assertEquals(0.81f, PlaybackLevel(90, false).playerVolume, 1e-6f)
        assertEquals(1f, PlaybackLevel(100, false).playerVolume, 0f)
        assertEquals(1f, PlaybackLevel(200, false).playerVolume, 0f)
    }

    @Test
    fun `only a level above normal or with even out needs an effect`() {
        assertFalse(PlaybackLevel(0, false).needsEffects)
        assertFalse(PlaybackLevel(50, false).needsEffects)
        assertFalse(PlaybackLevel(100, false).needsEffects)
        assertTrue(PlaybackLevel(110, false).needsEffects)
        assertTrue(PlaybackLevel(50, true).needsEffects)
    }

    @Test
    fun `the boost is relative loudness, 200 percent is the strongest at 1585 mB`() {
        assertEquals(0, PlaybackLevel.gainMillibels(0))
        assertEquals(0, PlaybackLevel.gainMillibels(50))
        assertEquals(0, PlaybackLevel.gainMillibels(100))
        assertEquals(927, PlaybackLevel.gainMillibels(150))
        assertEquals(1585, PlaybackLevel.gainMillibels(200))
        assertEquals(0, PlaybackLevel(70, true).boostMillibels)
    }

    @Test
    fun `with even out on the whole level is one gain, and the player stays at full volume above 0 percent`() {
        assertEquals(0f, PlaybackLevel.levelDb(100), 0f)
        assertEquals(15.85f, PlaybackLevel.levelDb(200), 0.01f)
        assertEquals(-12.04f, PlaybackLevel.levelDb(50), 0.01f)
        assertEquals(PlaybackLevel.LEVEL_FLOOR_DB, PlaybackLevel.levelDb(0), 0f)
        assertEquals(-40f, PlaybackLevel.levelDb(10), 0.01f)

        assertEquals(1f, PlaybackLevel(50, true).playerVolume, 0f)
        assertEquals(1f, PlaybackLevel(200, true).playerVolume, 0f)
        assertEquals("0 percent is silent through the player", 0f, PlaybackLevel(0, true).playerVolume, 0f)
        assertEquals("no LoudnessEnhancer boost with even out on", 0, PlaybackLevel(200, true).boostMillibels)
        assertEquals(1585, PlaybackLevel(200, false).boostMillibels)
    }

    @Test
    fun `a level is stored in the new form and read back`() {
        PlaybackLevels.set(context, "a.ogg", PlaybackLevel(50, true))

        assertEquals("v2:50|1", prefs.getString("a.ogg", null))
        assertEquals(PlaybackLevel(50, true), PlaybackLevels.get(context, "a.ogg"))
        assertEquals(PlaybackLevel(0, false), PlaybackLevel.decode("v2:0|0"))
    }

    @Test
    fun `an old boost value reads as 100 plus the boost, held at 200`() {
        prefs.edit().putString("a.ogg", "50|0").putString("b.ogg", "200|1").putString("c.ogg", "0|0").putString("d.ogg", "0|1").commit()

        assertEquals(PlaybackLevel(150, false), PlaybackLevels.get(context, "a.ogg"))
        assertEquals(PlaybackLevel(200, true), PlaybackLevels.get(context, "b.ogg"))
        assertEquals(PlaybackLevel.NORMAL, PlaybackLevels.get(context, "c.ogg"))
        assertEquals(PlaybackLevel(100, true), PlaybackLevels.get(context, "d.ogg"))
    }

    @Test
    fun `a new-form value out of range or off a step is unreadable`() {
        assertEquals(null, PlaybackLevel.decode("v2:210|0"))
        assertEquals(null, PlaybackLevel.decode("v2:55|0"))
        assertEquals(null, PlaybackLevel.decode("v2:-10|0"))
        assertEquals(null, PlaybackLevel.decode("v2:50|2"))
        assertEquals(null, PlaybackLevel.decode("v3:50|0"))
    }
}
