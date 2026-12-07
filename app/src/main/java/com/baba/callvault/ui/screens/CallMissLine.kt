/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.baba.callvault.R
import com.baba.callvault.system.health.AppStopHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The cause line under "a call was not recorded" (#71, BabApps #533): when the PHONE had closed the app at the call, say so; else the earlier line
 * for a force stop (by the user or the phone, which the history cannot tell apart); else nothing. [missed] is the card's first sentence.
 */
@Composable
internal fun callMissLine(missed: String, atMillis: Long, context: Context): String {
    val closedByPhone by produceState(false, atMillis) {
        value = withContext(Dispatchers.IO) { AppStopHistory.oemKillCovering(context, atMillis) != null }
    }
    if (closedByPhone) return missed + " " + stringResource(R.string.home_health_call_not_recorded_oem)
    val forceStopped = remember(atMillis) { AppStopHistory.wasForceStoppedDuring(context, atMillis) }
    return if (forceStopped) missed + " " + stringResource(R.string.home_health_call_not_recorded_force_stopped) else missed
}
