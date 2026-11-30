/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * The count of recorder-mode switches (design W1-G04 §5, the CH09 generation counter; G04 reads it only for the pending close).
 *
 * A request made in one mode must not be carried out in another: closing the off-Wi-Fi listener sends `usb:`, which restarts adbd
 * and stops a Shizuku server. [RecorderBackend]'s mode write bumps it (one line); a pending close remembers the value it was asked
 * under ([PendingDisarmStore]) and is dropped, never run, when the value moved. A durable file of its own so it survives the
 * process (a close asked for before an app restart is still judged against the switch that came after it).
 */
@DurablePrefs(offMain = "bump() runs inside the mode switch's own transaction thread; reads are cached prefs reads")
class TransportGenerationStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The current value; 0 before any switch was seen. */
    fun current(): Long = prefs.getLong(KEY, 0L)

    /** One more switch happened. Written with commit(): a kill right after the mode write must not lose it. */
    fun bump(): Long {
        val next = current() + 1
        prefs.edit().putLong(KEY, next).commit()
        return next
    }

    private companion object {
        const val FILE = "cv_transport_generation"
        const val KEY = "generation"
    }
}
