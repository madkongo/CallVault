/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.baba.callvault.utils.AppLogger

/**
 * The pairing refresh's wake-up alarm (BabApps #496, design E2 §1.4 T2): `RTC_WAKEUP` and allow-while-idle, because Android's own expiry is
 * wall-clock (`now > last + limit`) and the phone may be in Doze. Inexact on purpose: no exact-alarm permission, and the refresh starts a day
 * early. One pending alarm: setting it again replaces it.
 */
internal object PairingAlarm {
    const val ACTION = "com.baba.callvault.PAIRING_REFRESH_ALARM"
    private const val TAG = "CV:PairingAlarm"

    fun set(context: Context, wallMs: Long) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wallMs, pendingIntent(context)) }
            .onFailure { AppLogger.w(TAG, "The pairing alarm could not be set (${it.javaClass.simpleName})") }
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.cancel(pendingIntent(context)) }
            .onFailure { AppLogger.w(TAG, "The pairing alarm could not be cancelled (${it.javaClass.simpleName})") }
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, PairingAlarmReceiver::class.java).setAction(ACTION), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/**
 * A partial wakelock handed from the alarm's receiver to the run it starts (round 2 M2): the policy reads and the hop are covered, and the run
 * releases it in its `finally`. A timeout bounds it anyway. [release] is idempotent.
 */
internal class PairingWake(private val onRelease: () -> Unit) {
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) runCatching { onRelease() }
    }

    companion object {
        /** Over the hop's worst case by code: the 15 s cutoff before the fire plus [PairingHop.POST_FIRE_WORST_MS]. */
        const val WAKELOCK_MS = 90_000L

        fun acquire(context: Context): PairingWake? {
            val pm = context.getSystemService(PowerManager::class.java) ?: return null
            val lock = runCatching { pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cv:pairing-hop").apply { setReferenceCounted(false); acquire(WAKELOCK_MS) } }
                .getOrNull() ?: return null
            return PairingWake { if (lock.isHeld) lock.release() }
        }
    }
}

/** The alarm's broadcast (not exported). It only hands a wakelock to the worker; the work never runs on the main thread. */
class PairingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PairingAlarm.ACTION) return
        val app = context.applicationContext ?: context
        DuringCallsWd.requestAlarmWork(app, PairingWake.acquire(app))
    }
}
