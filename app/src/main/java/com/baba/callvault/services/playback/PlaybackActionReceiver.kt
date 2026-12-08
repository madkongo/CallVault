/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The buttons of the playback notice on Android 11-12 and its delete intent, all into one entry point. Not exported: only
 * our own notification sends it. A press that reaches a new process (the old one died) finds no playback and only clears the
 * left-over notice (design F8).
 */
class PlaybackActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val (command, source) = when (intent.action) {
            PlaybackNotice.ACTION_PLAY -> PlaybackSession.Command.PLAY to PlaybackSession.Source.NOTIFICATION
            PlaybackNotice.ACTION_PAUSE -> PlaybackSession.Command.PAUSE to PlaybackSession.Source.NOTIFICATION
            PlaybackNotice.ACTION_STOP -> PlaybackSession.Command.STOP to PlaybackSession.Source.NOTIFICATION
            else -> return
        }
        PlaybackSession.init(app)
        if (PlaybackSession.isIdle()) {
            PlaybackSession.clearStaleNotice(app)
            return
        }
        PlaybackSession.command(command, source)
    }
}
