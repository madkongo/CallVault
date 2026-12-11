/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.LogKeyed

/**
 * Who asked for a mode change, for the setup journal's "Mode change: A -> B, triggered by X" line (BabApps #484 SJ2): the CLASS of the first frame
 * outside the switch code, as a closed list of our own classes, like [BringUpCaller]. The line names the constant, never a frame. A class that is
 * not listed is `null` here and the line then says how long its name is, never the name; SetupSj2ClosedWordsCoverageTest holds the list to the callers in the code.
 */
enum class ModeChangeTrigger(val cls: String, override val logKey: String) : LogKeyed {
    PRIVILEGED_MODE_SUB_SECTION("PrivilegedModeSubSection", "privileged-mode-sub-section"),
    PERMISSIONS_SCREEN("PermissionsScreen", "permissions-screen"),
    MODE_SWITCH_DIALOG("ModeSwitchDialog", "mode-switch-dialog"),

    UNKNOWN("", "unknown"),
    ;

    companion object {
        /** The trigger [com.baba.callvault.utils.SetupSnapshot.triggerOf] names (`Class.method`, or `unknown`): its class, a screen's file class folded into the screen. */
        fun of(trigger: String): ModeChangeTrigger? {
            if (trigger == "unknown") return UNKNOWN
            val simple = trigger.substringBefore('.').substringBefore('$').removeSuffix("Kt")
            return entries.firstOrNull { it.cls.isNotEmpty() && it.cls == simple } 
        }
    }
}
