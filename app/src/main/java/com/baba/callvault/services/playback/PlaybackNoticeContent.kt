/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.media.session.PlaybackState
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController.Phase

/**
 * What the playback notice says and offers (design §7.2, review R2-L1). One pure function, so the privacy rules are one
 * table. The title and the media metadata use the same answer; the call's name never leaves the app with the app lock on,
 * and never shows on a locked phone.
 */
object PlaybackNoticeContent {

    enum class Title { PRIVATE, LABEL }

    enum class StateLine { PLAYING, PAUSED, WAITS_FOR_CALL }

    /**
     * @param offLockScreen paused on a phone that counts as locked ([hiddenFromLockScreen]) and not waiting for a call: the notice
     * is withdrawn and the media session made inactive, so no lock-screen media card at all (owner, OP12 2026-12-09: withholding
     * Play still left the card). Playing keeps the card with Pause and Stop; "waits for the call" keeps its notice.
     */
    data class Content(val title: Title, val stateLine: StateLine, val offersPlay: Boolean, val offLockScreen: Boolean = false)

    /**
     * Whether the phone counts as locked for the name. A screen that is off or not interactive counts as locked even when the
     * keyguard has not engaged yet (a delayed lock), and anything unreadable counts as locked (review R2-M1).
     */
    fun hiddenFromLockScreen(interactive: Boolean?, keyguardLocked: Boolean?): Boolean = interactive != true || keyguardLocked != false

    /**
     * The media session's actions. Android 13+ SystemUI draws Play from ACTION_PLAY **or** ACTION_PLAY_PAUSE
     * (SystemUI MediaActions.includesAction), so a paused session that must not offer Play advertises neither; while playing,
     * PLAY_PAUSE stays for the Pause button and the headset. No SKIP_TO_PREVIOUS/NEXT: slot 2 then takes the custom Stop.
     */
    fun sessionActions(active: Boolean, offersPlay: Boolean): Long {
        var actions = PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO
        if (active || offersPlay) actions = actions or PlaybackState.ACTION_PLAY_PAUSE
        if (offersPlay) actions = actions or PlaybackState.ACTION_PLAY
        return actions
    }

    /**
     * @param appUsable CallVault is on screen and, with the app lock on, unlocked (not merely visible behind the lock prompt).
     * @param modeListenerAvailable whether a mode change is announced; without it a "waits for the call" notice must still offer Play, or it never clears.
     */
    fun of(
        appLockOn: Boolean,
        keyguardLocked: Boolean,
        appUsable: Boolean,
        phase: Phase,
        blockedByCall: Boolean,
        label: String?,
        modeListenerAvailable: Boolean,
    ): Content {
        val active = phase == Phase.PLAYING || phase == Phase.LOADING
        val showsName = !appLockOn && !keyguardLocked && label != null && (active || appUsable)
        val line = when {
            blockedByCall -> StateLine.WAITS_FOR_CALL
            active -> StateLine.PLAYING
            else -> StateLine.PAUSED
        }
        val callBlocksPlay = blockedByCall && modeListenerAvailable
        val lockAllows = !appLockOn || appUsable
        // Security review 2.5.2, N1: the lock-screen media controls draw Play from the session, so a locked phone offers none
        // (app lock on or off). Pause and Stop are not part of this and stay.
        return Content(
            title = if (showsName) Title.LABEL else Title.PRIVATE,
            stateLine = line,
            offersPlay = phase == Phase.PAUSED && !callBlocksPlay && lockAllows && !keyguardLocked,
            offLockScreen = phase == Phase.PAUSED && !blockedByCall && keyguardLocked,
        )
    }
}
