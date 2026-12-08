/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.integrations.adb.WifiState

/**
 * Why the recorder was not up when the boot bring-up gave up (audit #13, review C48c). BabApps #538: the hold for it is now the per-boot start-up
 * window ([StartupWindow]); this only names the reason for the logs and tests.
 */
enum class BootDownReason {
    /** No Wi-Fi association yet: Wireless debugging cannot run, and after a reboot Wi-Fi is often still joining. */
    NO_WIFI,

    /** Anything else; never given a grace period. */
    OTHER;

    companion object {
        /** Shizuku mode needs no Wi-Fi to bring the recorder up, so "no Wi-Fi" is never its reason and nothing is deferred for it. */
        fun of(wifi: WifiState, shizukuMode: Boolean = false): BootDownReason =
            if (!shizukuMode && wifi == WifiState.NOT_CONNECTED) NO_WIFI else OTHER
    }
}
