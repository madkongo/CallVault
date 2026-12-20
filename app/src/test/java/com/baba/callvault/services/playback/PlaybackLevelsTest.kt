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
    fun `the boost is held inside 0 to 200 and snapped to steps of 10`() {
        assertEquals(200, PlaybackLevel.of(500, false).boostPercent)
        assertEquals(0, PlaybackLevel.of(-20, false).boostPercent)
        assertEquals(120, PlaybackLevel.of(117, false).boostPercent)
    }

    @Test
    fun `the gain is heard loudness, 10 dB per doubling`() {
        assertEquals(0, PlaybackLevel.gainMillibels(0))
        assertEquals(585, PlaybackLevel.gainMillibels(50))
        assertEquals(1000, PlaybackLevel.gainMillibels(100))
        assertEquals(1585, PlaybackLevel.gainMillibels(200))
    }
}
