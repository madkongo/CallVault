/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * When Home's status card must be worked out again without waiting for a resume (review C24): the recorder
 * connecting or going away, and Wi-Fi coming or going. The "Needs Wi-Fi to record" card is decided from both, and
 * was read once, so it stayed red over a recorder that had connected, and a READY card stayed after Wi-Fi went.
 * The stored recording-folder answer is one more: a re-check that confirms the folder gone (or usable again) turns the
 * card at once (OnePlus 9 Pro, 2026-11-20).
 */
object ReadinessRecompute {

    /**
     * One event per change. The current values of [connected] and [folderChanges] are skipped: Home has just computed
     * the status from them.
     */
    fun triggers(
        connected: Flow<Boolean>,
        wifiChanges: Flow<Unit>,
        folderChanges: StateFlow<Long>? = null,
        recordingLive: StateFlow<*>? = null,
        downAlert: StateFlow<Boolean>? = null,
    ): Flow<Unit> {
        val sources = ArrayList<Flow<Unit>>(5)
        sources += connected.drop(1).map { }
        sources += wifiChanges
        folderChanges?.let { sources += it.drop(1).map { } }
        // A call starting or ending: the card says "Recording in progress" meanwhile (UI-1).
        recordingLive?.let { sources += it.drop(1).map { } }
        // The recorder-down alert going up or down (G07-B r2 M1): never Ready under it.
        downAlert?.let { sources += it.drop(1).map { } }
        return merge(*sources.toTypedArray())
    }
}
