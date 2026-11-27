/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.work.Constraints
import androidx.work.NetworkType

/**
 * T6 of G16 §4.1: the network each Drive job waits for, in one place. The copy workers (the after-call route, routeSidecar, the
 * catch-up) and the sweep wait for a network that is not roaming. [signature] names the rule, so a scheduler whose request was built
 * under another rule re-enqueues it.
 */
object DriveNetworkRule {
    fun networkType(context: Context): NetworkType = NetworkType.NOT_ROAMING

    fun copyConstraints(context: Context): Constraints = Constraints.Builder().setRequiredNetworkType(networkType(context)).build()

    fun sweepConstraints(context: Context): Constraints = copyConstraints(context)

    fun signature(context: Context): String = "net-not-roaming"
}
