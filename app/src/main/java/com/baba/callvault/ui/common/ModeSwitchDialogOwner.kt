/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.runtime.mutableStateListOf

/**
 * Which composed switch screen shows the mode-switch dialog (r2, general L2): the most recent one to appear. When it leaves, the one
 * before takes over, so two screens composed at once never stack two dialogs for the one switch. Main thread only (composition).
 */
internal class ModeSwitchDialogOwner {
    private val claims = mutableStateListOf<Any>()

    fun claim(token: Any) {
        claims.remove(token)
        claims.add(token)
    }

    fun release(token: Any) {
        claims.remove(token)
    }

    fun owns(token: Any): Boolean = claims.lastOrNull() === token
}
