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
 * `adb shell run-as com.baba.callvault touch files/repair/fault_repair_force_fail`. Release builds never read them ([take] is gated on
 * BuildConfig.DEBUG, a compile-time constant). One-shot faults remove their file when they fire, so a crash fault cannot repeat on the next start.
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

    fun file(dir: File, fault: Fault): File = File(dir, "fault_" + fault.name.lowercase())

    /**
     * Whether [fault] is armed in a debug build. The gate is the compile-time constant BuildConfig.DEBUG, never a mutable flag, so
     * R8 folds this to false in release; every call site also tests `BuildConfig.DEBUG &&` itself, so the hook's body (the
     * killProcess, the sleep) is dropped there too (pinned by RepairDebugFaultsTest).
     */
    fun take(dir: File, fault: Fault): Boolean = com.baba.callvault.BuildConfig.DEBUG && armed(dir, fault)

    /** The file check behind [take], without the build gate: the unit-test seam. A one-shot fault is disarmed (its file removed) as it is reported. */
    internal fun armed(dir: File, fault: Fault): Boolean {
        val f = file(dir, fault)
        if (!f.exists()) return false
        if (fault.oneShot) f.delete()
        return true
    }
}
