/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/** What the watch can do on this phone (design 2026-12-10 §5.1): fixed per host mode × Android at build time, lowered only at run time. */
enum class WatchCell { RECORD, COUNT_ONLY, NOT_COVERED }

/** Which recorder host runs the watch (§5.10). */
enum class WatchHostMode { STANDALONE, SHIZUKU, ROOT }

/**
 * One cell of the allow-list. [reason] is a closed word for the dump and the notice; [needsScrcpy] marks a cell whose capture works only
 * through the scrcpy fallback (A12, and A11's screen-on trick), which needs the recorder's own APK on disk; [screenRule] marks A11's
 * "screen on and unlocked at the capture start" rule.
 */
data class CellRead(val cell: WatchCell, val reason: String, val needsScrcpy: Boolean = false, val screenRule: Boolean = false)

/**
 * The build allow-list (§5.1, D4) with the gates still open on 2026-12-10: G-SHZ (every Shizuku cell), G-ROOT (root 11/14/16) and G-A11K
 * (standalone 11). A cell whose gate has not passed is COUNT_ONLY: the watch counts its calls (so the notice can name them) and never
 * captures. Slice 5 flips one cell per gate, one commit per gate.
 */
object CallWatchSupport {
    const val MIN_API = 30
    const val MAX_MEASURED_API = 37

    fun cell(mode: WatchHostMode?, sdk: Int): CellRead {
        if (mode == null) return CellRead(WatchCell.NOT_COVERED, "no_host")
        if (sdk < MIN_API) return CellRead(WatchCell.NOT_COVERED, "api_below_30")
        if (sdk > MAX_MEASURED_API) return CellRead(WatchCell.COUNT_ONLY, "api_unmeasured")
        return when (mode) {
            WatchHostMode.STANDALONE -> standalone(sdk)
            // G-SHZ: the register + capture probe inside CallVault's real RecorderUserService has not run yet.
            WatchHostMode.SHIZUKU -> CellRead(WatchCell.COUNT_ONLY, "gate_shizuku")
            WatchHostMode.ROOT -> root(sdk)
        }
    }

    private fun standalone(sdk: Int): CellRead = when (sdk) {
        // G-A11K (a PIN keyguard run) has not passed: screen on + unlocked is the only way, and it is unmeasured with a keyguard.
        30 -> CellRead(WatchCell.COUNT_ONLY, "gate_a11_keyguard", needsScrcpy = true, screenRule = true)
        // Direct capture is refused by AppOps on 31-32 (`uid:2000` attribution): only the scrcpy fallback records.
        31, 32 -> CellRead(WatchCell.RECORD, "scrcpy_only", needsScrcpy = true)
        else -> CellRead(WatchCell.RECORD, "measured")
    }

    private fun root(sdk: Int): CellRead = when (sdk) {
        30, 34, 36 -> CellRead(WatchCell.COUNT_ONLY, "gate_root")
        else -> CellRead(WatchCell.COUNT_ONLY, "root_unmeasured")
    }
}
