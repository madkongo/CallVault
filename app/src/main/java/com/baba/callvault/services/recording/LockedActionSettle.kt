/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper

/**
 * Waits once for the phone to finish unlocking before the fence refuses (W3-G13 §16.4): a button tapped within the unlock
 * lag reads locked for a moment. The first of the user-present broadcast and [LockedActionFence.SETTLE_MS] reads the lock
 * again and reports it. Main thread only; never a blocking wait. Holds nothing after it reports.
 */
internal class LockedActionSettle(private val context: Context, private val handler: Handler = Handler(Looper.getMainLooper())) {

    fun settle(readAgain: () -> LockReading, report: (unlocked: Boolean) -> Unit) {
        var done = false
        lateinit var receiver: BroadcastReceiver
        lateinit var timeout: Runnable
        val finish = {
            if (!done) {
                done = true
                handler.removeCallbacks(timeout)
                runCatching { context.unregisterReceiver(receiver) }
                report(LockedActionFence.afterSettle(readAgain()))
            }
        }
        timeout = Runnable { finish() }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) = finish()
        }
        val registered = runCatching {
            // ACTION_USER_PRESENT is a protected broadcast: only the system can send it, so the receiver needs no export flag
            // (and ContextCompat's not-exported form would add a permission check this system broadcast does not need).
            context.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_PRESENT))
        }.isSuccess
        // No receiver is not a reason to wait longer; the timed read below still decides.
        handler.postDelayed(timeout, if (registered) LockedActionFence.SETTLE_MS else 0L)
    }
}
