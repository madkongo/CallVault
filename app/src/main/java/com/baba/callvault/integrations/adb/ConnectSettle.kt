/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.DebugFaults

/**
 * The pause after every new ADB connection before it is handed out (G06-C, #281, design §3.2).
 *
 * **The value stays at [DEFAULT_MS].** f61dc24a8 found a race with libadb 3.1.1 (the version shipped now) that this pause
 * avoids, and the library's own connect waits for its connection signal, so the cause is not understood. A shorter pause
 * waits for evidence.
 *
 * The evidence is the debug-only fault `connect_settle_ms=<ms>` (D1): on a debug build it replaces the pause, so an emulator
 * or a test phone can try shorter ones and watch whether the first shell after the connect still answers (the launcher's
 * own "shell became ready after N probes" line). A release build never reads the property: [DebugFaults.current] answers
 * NONE there, so this always returns [DEFAULT_MS].
 */
internal object ConnectSettle {
    /** The shipped pause. Changing it is a design change (§3.2), not a tuning. */
    const val DEFAULT_MS = 2_500L

    /** The pause to sleep now: [DEFAULT_MS], or the debug fault's value when it is set. */
    fun ms(faults: DebugFaults.Set): Long =
        if (faults.has(DebugFaults.Fault.CONNECT_SETTLE_MS)) faults.ms(DebugFaults.Fault.CONNECT_SETTLE_MS) else DEFAULT_MS
}
