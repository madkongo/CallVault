/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

/**
 * Quick Settings tile that toggles the master recording switch — ACTIVE ⇄ STOPPED — from the
 * notification shade, without opening the app (a tester's one-tap request). The side effects of turning it
 * off (tear the daemon down) or on (bring it back) run on [RecordingSwitch], off the main thread.
 *
 * Lock screen (W3-G13 §2.2, N2-027): turning recording ON stays one tap, but turning it OFF while the phone is locked, or
 * while the lock cannot be read, goes through [unlockAndRun]: nobody holding a locked phone can stop recording from the shade.
 * After the unlock the switch is read again and applied only if it is still the opposite of what the tap meant.
 */
class RecordingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        render(AppPreferences(this).getRecordingState())
    }

    override fun onClick() {
        super.onClick()
        val next = nextOf(AppPreferences(this).getRecordingState())
        // isLocked is the platform's own answer for this tile; an exception is an unreadable lock, treated as locked.
        val locked = runCatching { isLocked }.getOrNull()
        if (!TilePolicy.needsUnlock(next, locked)) {
            applyAndRender(next)
            return
        }
        AppLogger.i(TAG, SafeLine.of(UiLines.LOCK_TILE_ASKS_UNLOCK, Arg.code(if (locked == null) LockReading.UNKNOWN else LockReading.LOCKED)).render())
        runCatching { unlockAndRun { applyIfUnchanged(next) } }
            .onFailure { AppLogger.w(TAG, SafeLine.of(UiLines.LOCK_TILE_UNLOCK_FAILED, Arg.cls(it)).render()) }
    }

    /** Re-reads the switch after the unlock and applies only a change that is still the opposite of the tap's meaning. */
    internal fun applyIfUnchanged(next: RecordingState) {
        if (!TilePolicy.stillApplies(AppPreferences(this).getRecordingState(), next)) {
            AppLogger.i(TAG, SafeLine.of(UiLines.LOCK_TILE_UNCHANGED).render())
            render(AppPreferences(this).getRecordingState())
            return
        }
        applyAndRender(next)
    }

    private fun applyAndRender(next: RecordingState) {
        render(next) // reflect the user's tap at once; the lifecycle work follows off-thread
        val app = applicationContext
        Thread({ RecordingSwitch.apply(app, next) }, "cv-tile-apply").apply { isDaemon = true }.start()
    }

    private fun nextOf(current: RecordingState): RecordingState = when (current) {
        RecordingState.ACTIVE -> RecordingState.STOPPED
        RecordingState.STOPPED -> RecordingState.ACTIVE
    }

    private fun render(state: RecordingState) {
        val tile = qsTile ?: return
        tile.state = if (state == RecordingState.ACTIVE) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        tile.subtitle = getString(
            when (state) {
                RecordingState.ACTIVE -> R.string.tile_recording_on
                RecordingState.STOPPED -> R.string.tile_recording_stopped
            }
        )
        tile.icon = Icon.createWithResource(this, R.drawable.ic_mic)
        tile.updateTile()
    }

    private companion object {
        const val TAG = "CV:RecordingTile"
    }
}

/** The tile's lock rule as pure decisions, so it is testable without a service. */
internal object TilePolicy {
    /** Only turning recording OFF is held for the unlock; a locked or unreadable lock both hold it. */
    fun needsUnlock(next: RecordingState, locked: Boolean?): Boolean = next == RecordingState.STOPPED && locked != false

    /** After the unlock the switch must still be the opposite of [next]; if it already equals it, something else changed it. */
    fun stillApplies(current: RecordingState, next: RecordingState): Boolean = current != next
}
