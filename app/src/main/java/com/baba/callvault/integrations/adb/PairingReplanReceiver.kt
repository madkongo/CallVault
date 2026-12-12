/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.ProcessScope
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Plans the pairing refresh's wake-up alarm again after the events that lose it (BabApps #496, coordinator round 1b): a reboot, a clock or time-zone
 * change, and an app update. A lost alarm would mean a lost pairing. Not exported: these are system broadcasts, delivered to a private receiver.
 * The work runs off the main thread under `goAsync`.
 */
class PairingReplanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!handles(intent.action)) return
        val app = context.applicationContext ?: context
        val pending = goAsync()
        ProcessScope.scope.launch(Dispatchers.IO) {
            try {
                if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) PairingClockReset.onAppUpdated(PairingClockStore(app))
                PairingRefreshRunner.replan(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "The pairing alarm could not be planned again (${e.javaClass.simpleName})")
            } finally {
                pending.finish()
            }
        }
    }

    internal companion object {
        private const val TAG = "CV:PairingReplan"

        private val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED,
        )

        fun handles(action: String?): Boolean = action != null && action in ACTIONS
    }
}
