/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Intent

/**
 * The SIM name on "Recording call — …", and the rule for a dismissed standby notice.
 *
 * Removing our own notice when the call ends delivers the same dismiss as a swipe. Reposting then
 * leaves "Call in progress — Not recording" up, with no call left to stop it.
 */
internal object SimNotice {
    const val EXTRA = "com.baba.callvault.EXTRA_SIM_LABEL"

    var label: String? = null
        private set

    fun read(intent: Intent?) {
        label = intent?.getStringExtra(EXTRA)?.takeIf { it.isNotBlank() }
    }
}
