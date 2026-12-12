/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

/**
 * When the Wi-Fi auto-approve row says "You had this on" (N2-077, G09-C design 5.1): the switch is off, 2.5.1 left its mark
 * from a move to Shizuku, and we are in Shizuku mode (standalone restores it). Pure.
 */
object WifiApproveMarkHint {
    fun shows(switchOn: Boolean, marked: Boolean, shizukuMode: Boolean): Boolean = !switchOn && marked && shizukuMode
}
