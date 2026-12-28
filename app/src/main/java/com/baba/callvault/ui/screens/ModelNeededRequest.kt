/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * A tap on the "transcription is waiting for a speech model" notice
 * ([com.baba.callvault.ui.navigation.NotificationDestination.ModelNeeded], BabApps #576) asked for Settings at the
 * transcription group, where the model is downloaded or imported. Process-wide and one-shot, like [HttpOkQuestion]: a process
 * death drops it, and the notice and the Settings warning still say where.
 */
object ModelNeededRequest {
    private val asked = MutableStateFlow(false)
    val wanted: StateFlow<Boolean> = asked

    fun request() {
        asked.value = true
    }

    /** Taken by whoever acts on it; true when it was still asked for. */
    fun take(): Boolean = asked.getAndUpdate { false }
}
