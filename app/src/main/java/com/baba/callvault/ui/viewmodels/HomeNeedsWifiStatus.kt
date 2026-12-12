/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords

/**
 * BabApps #554 S-6/S-7 (review R2-M1): the Home card for every off-Wi-Fi notice (NEEDS_WIFI, NEEDS_WIFI_TO_RESTART,
 * NEEDS_WIFI_ADBD_STOPPED). With offline recording on (RESTARTED, NO_PROOF) it is the Wi-Fi card, never the old one that says
 * to turn "Keep recording off Wi-Fi" on; with it off (TODAY) the old card stays, whose advice is true there.
 */
internal fun needsWifiStatus(w: RestartWords): HomeViewModel.HomeStatus = when (w) {
    RestartWords.RESTARTED -> HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED
    RestartWords.NO_PROOF -> HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL
    RestartWords.TODAY -> HomeViewModel.HomeStatus.NEEDS_WIFI
}
