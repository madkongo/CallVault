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

    /** A read of the call state failed (G04-D): unknown is never "no call". */
    UNREADABLE(AdbLines.CB_UNREADABLE),

    /** The recorder mode was switched since the close was asked for, or is not built-in: `usb:` would stop a Shizuku server (G04-D). */
    MODE_CHANGED(AdbLines.CB_MODE_CHANGED),
}

/** What the Settings toggle says when [this] refuses an arm: a live recording keeps its own words, every other reason is a call (G04-D). */
internal fun CallBlock.toBusyArm(): LoopbackArm = if (this == CallBlock.RECORDING_LIVE) LoopbackArm.BUSY_RECORDING else LoopbackArm.BUSY_CALL
