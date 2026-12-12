/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** GitHub #96 design §7.2 + review R2-L1: what the notice says and offers, as one pure function. */
class PlaybackNoticeContentTest {

    private fun content(
        lockOn: Boolean = false,
        keyguard: Boolean = false,
        usable: Boolean = false,
        phase: Phase = Phase.PAUSED,
        blocked: Boolean = false,
        label: String? = "Dana",
        listener: Boolean = true,
    ) = PlaybackNoticeContent.of(lockOn, keyguard, usable, phase, blocked, label, listener)

    @Test
    fun lock_on_never_shows_the_name_in_any_state() {
        for (phase in listOf(Phase.LOADING, Phase.PLAYING, Phase.PAUSED)) {
            for (usable in listOf(true, false)) for (keyguard in listOf(true, false)) {
                assertEquals("$phase $usable $keyguard", PlaybackNoticeContent.Title.PRIVATE, content(lockOn = true, keyguard = keyguard, usable = usable, phase = phase).title)
            }
        }
    }

    @Test
    fun lock_on_offers_play_only_while_the_app_is_on_screen_and_unlocked() {
        assertFalse("shade, app not usable", content(lockOn = true, usable = false).offersPlay)
        assertTrue("app on screen and unlocked", content(lockOn = true, usable = true).offersPlay)
    }

    @Test
    fun lock_off_phone_locked_hides_the_name_and_offers_no_play() {
        // Security review 2.5.2, N1: the lock-screen media controls draw Play from the session, so a locked phone must not
        // offer it, or anyone holding the phone can play a paused call aloud. Pause and Stop stay (they are not in offersPlay).
        val c = content(keyguard = true, phase = Phase.PLAYING)
        assertEquals(PlaybackNoticeContent.Title.PRIVATE, c.title)
        assertFalse(content(keyguard = true).offersPlay)
        assertFalse(content(keyguard = true, usable = true).offersPlay)
        assertTrue("unlocked again: Play comes back", content(keyguard = false).offersPlay)
    }

    @Test
    fun lock_off_names_the_call_while_playing_or_while_the_app_is_open() {
        assertEquals(PlaybackNoticeContent.Title.LABEL, content(phase = Phase.PLAYING).title)
        assertEquals(PlaybackNoticeContent.Title.LABEL, content(phase = Phase.LOADING).title)
        assertEquals(PlaybackNoticeContent.Title.LABEL, content(phase = Phase.PAUSED, usable = true).title)
    }

    @Test
    fun lock_off_paused_out_of_sight_is_generic() {
        assertEquals(PlaybackNoticeContent.Title.PRIVATE, content(phase = Phase.PAUSED, usable = false).title)
    }

    @Test
    fun no_label_means_a_generic_title() {
        assertEquals(PlaybackNoticeContent.Title.PRIVATE, content(phase = Phase.PLAYING, label = null).title)
    }

    @Test
    fun a_call_blocks_play_and_says_why() {
        val c = content(blocked = true, usable = true)
        assertFalse(c.offersPlay)
        assertEquals(PlaybackNoticeContent.StateLine.WAITS_FOR_CALL, c.stateLine)
    }

    @Test
    fun without_a_mode_listener_play_stays_offered_so_a_stuck_line_can_clear() {
        val c = content(blocked = true, usable = true, listener = false)
        assertTrue(c.offersPlay)
        assertEquals(PlaybackNoticeContent.StateLine.WAITS_FOR_CALL, c.stateLine)
    }

    @Test
    fun play_is_only_ever_offered_when_paused() {
        assertFalse(content(phase = Phase.PLAYING).offersPlay)
        assertFalse(content(phase = Phase.LOADING).offersPlay)
    }

    @Test
    fun state_lines_follow_the_phase() {
        assertEquals(PlaybackNoticeContent.StateLine.PLAYING, content(phase = Phase.PLAYING).stateLine)
        assertEquals(PlaybackNoticeContent.StateLine.PAUSED, content(phase = Phase.PAUSED).stateLine)
    }

    @Test
    fun a_screen_that_is_off_counts_as_locked_even_before_the_keyguard_engages() {
        assertTrue("screen off, lock delayed", PlaybackNoticeContent.hiddenFromLockScreen(interactive = false, keyguardLocked = false))
        assertTrue("screen on, keyguard up", PlaybackNoticeContent.hiddenFromLockScreen(interactive = true, keyguardLocked = true))
        assertFalse("screen on, unlocked", PlaybackNoticeContent.hiddenFromLockScreen(interactive = true, keyguardLocked = false))
    }

    @Test
    fun an_unreadable_screen_or_keyguard_counts_as_locked() {
        assertTrue(PlaybackNoticeContent.hiddenFromLockScreen(interactive = null, keyguardLocked = false))
        assertTrue(PlaybackNoticeContent.hiddenFromLockScreen(interactive = true, keyguardLocked = null))
        assertTrue(PlaybackNoticeContent.hiddenFromLockScreen(interactive = null, keyguardLocked = null))
    }
}
