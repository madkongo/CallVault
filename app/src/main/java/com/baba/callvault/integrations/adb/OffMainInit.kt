/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.integrations.adb

import android.os.Looper

/**
 * One-time creation of a process-wide holder that reads or writes storage (the ledger, the refusal latch), kept off the main looper: when the main
 * looper is the caller, the work runs on [BoundedCall]'s worker and the main thread waits at most [capMs]. A worker that is busy or late falls back to
 * doing it here (once, rare); the holders are made lazily by their first user, not in Application.onCreate.
 */
internal object OffMainInit {
    fun onMainLooper(): Boolean = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    fun <T : Any> run(name: String, capMs: Long, block: () -> T): T {
        if (!onMainLooper()) return block()
        return (BoundedCall.run(name, capMs, work = block) as? BoundedResult.Done)?.value ?: block()
    }
}
