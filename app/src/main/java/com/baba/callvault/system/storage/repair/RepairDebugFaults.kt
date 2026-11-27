/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import java.io.File

/**
 * Debug-build faults for the coordinator's device runs (G02-E §7: runs 5, 6, 9, 10). Armed by a file in `filesDir/repair/`, e.g.
 * `adb shell run-as com.baba.callvault touch files/repair/fault_repair_force_fail`. Release builds never read them ([enabled] is
 * BuildConfig.DEBUG). One-shot faults remove their file when they fire, so a crash fault cannot repeat on the next start.
 */
object RepairDebugFaults {
    enum class Fault(val oneShot: Boolean) {
        /** Every repair answers FAILED(VERIFY): run 5 (D6, "Save raw file anyway"). */
        REPAIR_FORCE_FAIL(false),
        /** Every stop check sleeps 1 s, so a repair takes minutes: run 6 (D12, a call during the repair). */
        REPAIR_SLOW(false),
        /** The process dies right after the publish settled, before the hand-offs and the raw delete: run 9 (D20). */
        REPAIR_CRASH_AFTER_PUBLISH(true),
        /** The process dies with half the bytes copied into the folder: run 10 (r2 N4). */
        REPAIR_CRASH_MID_COPY(true),
    }

    @Volatile internal var enabled: Boolean = com.baba.callvault.BuildConfig.DEBUG

    fun file(dir: File, fault: Fault): File = File(dir, "fault_" + fault.name.lowercase())

    /** Whether [fault] is armed; a one-shot fault is disarmed (its file removed) as it is reported. */
    fun take(dir: File, fault: Fault): Boolean {
        if (!enabled) return false
        val f = file(dir, fault)
        if (!f.exists()) return false
        if (fault.oneShot) f.delete()
        return true
    }
}
