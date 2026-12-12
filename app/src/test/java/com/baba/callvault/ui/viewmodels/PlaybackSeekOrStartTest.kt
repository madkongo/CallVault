/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.net.Uri
import com.baba.callvault.ui.viewmodels.PlaybackControls.SeekPlan
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G11-C §4.2 (N2-136): a tap on the waveform before Play starts playback there; on the loaded track it only moves it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackSeekOrStartTest {

    private val mine: Uri = Uri.parse("content://callvault.test/mine.ogg")
    private val other: Uri = Uri.parse("content://callvault.test/other.ogg")

    @Test
    fun the_loaded_track_is_moved_in_place_in_every_loaded_phase() {
        listOf(Phase.PLAYING, Phase.PAUSED, Phase.LOADING).forEach { phase ->
            assertEquals(phase.name, SeekPlan.SEEK_LOADED, PlaybackControls.seekOrStart(PlaybackState(activeUri = mine, phase = phase), mine))
        }
    }

    @Test
    fun an_idle_player_or_another_recording_or_a_failed_track_starts_playback_there() {
        assertEquals(SeekPlan.START_THERE, PlaybackControls.seekOrStart(PlaybackState(), mine))
        assertEquals(SeekPlan.START_THERE, PlaybackControls.seekOrStart(PlaybackState(activeUri = other, phase = Phase.PLAYING), mine))
        // ERROR reloads through the start branch.
        assertEquals(SeekPlan.START_THERE, PlaybackControls.seekOrStart(PlaybackState(activeUri = mine, phase = Phase.ERROR), mine))
        assertEquals(SeekPlan.START_THERE, PlaybackControls.seekOrStart(PlaybackState(activeUri = mine, phase = Phase.IDLE), mine))
    }
}
