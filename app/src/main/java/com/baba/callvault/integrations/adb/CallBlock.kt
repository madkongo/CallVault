/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.templates.AdbLines

/** Why the off-Wi-Fi listener may not be closed right now (BabApps #484 F-end): a closed set, each with its own log word. */
enum class CallBlock(val word: AdbLines) {
    RECORDING_LIVE(AdbLines.CB_RECORDING_LIVE),
    CALL_UP(AdbLines.CB_CALL_UP),
    LOCAL_FALLBACK(AdbLines.CB_LOCAL_FALLBACK),
}
