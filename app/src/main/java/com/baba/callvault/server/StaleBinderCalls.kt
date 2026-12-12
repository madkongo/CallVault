/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.safelog.SafeLine

/** A bounded binder call whose end is told apart: done, timed out (it may still run), refused because an earlier one hangs, or threw. */
internal interface StaleCalls {
    fun <T : Any> run(ms: Long, block: () -> T): BoundedResult<T>
}

/**
 * The binder calls into the kept STALE recorder (r2 Kotlin M1). A call into a wedged daemon (stopped, hung) cannot be cancelled: on the shared
 * `cv-swap-bound` worker it blocked every later bounded read, so an ordinary successor swap or `killOthers` queued behind it and failed. Here each
 * call has its own daemon thread ([BoundedCall]) and ONE may be in flight: while a hung one runs the next returns [BoundedResult.Busy] at once, so
 * only the hand-over run is refused and the swap worker is never touched. Every give-up is one typed always-on line through [log].
 */
internal object StaleBinderCalls : StaleCalls {
    /** Where the typed lines go (the app log); set once the wiring has a context. */
    @Volatile var log: (SafeLine) -> Unit = {}

    override fun <T : Any> run(ms: Long, block: () -> T): BoundedResult<T> =
        BoundedCall.run(BoundedName.HANDOVER_STALE, ms, { log(it) }) { block() }

    /** The value when the call finished in time, else null (timed out, refused, threw): unknown, never "done". */
    fun <T : Any> runOrNull(ms: Long, block: () -> T): T? = (run(ms, block) as? BoundedResult.Done)?.value
}
