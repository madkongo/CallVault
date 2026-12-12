/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** `AudioManager.MODE_*` values the gate reads (plain numbers: this file has no Android types). */
internal object CallMode {
    const val NORMAL = 0
    const val RINGTONE = 1
    const val IN_CALL = 2
    const val IN_COMMUNICATION = 3
}
