/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The mode owner from AudioService's own `- Mode owner:` block in `dumpsys audio`, for builds that print no
 * `mAudioModeOwner` line (madkongo/CallVault#101: HyperOS on SDK 34 prints only this block and a bare `mModeOwnerPid`):
 *
 * ```
 * - Mode owner:
 *   - Mode: MODE_IN_COMMUNICATION
 *   - Pid: 27022
 *   - Uid: 10198
 * - Mode owner stack:
 * ```
 *
 * Same meaning as the `mAudioModeOwner` line: `None` or another mode = EMPTY, a platform uid = EMPTY (neutral),
 * an app uid in communication mode = that owner, a block without a mode or uid = UNREAD.
 */
internal object AudioServiceModeOwnerBlock {

    private const val HEADER = "- Mode owner:"
    private val MODE = Regex("""^\s*- Mode: (\w+)""")
    private val UID = Regex("""^\s*- Uid: (\d+)""")
    private const val APP_UID_START = 10_000

    fun read(dump: String?): VoipCallCandidates.Mode {
        val lines = dump?.lines() ?: return VoipCallCandidates.Mode.Unread
        val start = lines.indexOfFirst { it.trimEnd() == HEADER }
        if (start < 0) return VoipCallCandidates.Mode.Unread
        // The block runs until the next top-level "- " item ("- Mode owner stack:") or a blank line.
        val block = lines.drop(start + 1).takeWhile { it.isNotBlank() && !it.startsWith("- ") }
        if (block.any { it.trim() == "None" }) return VoipCallCandidates.Mode.Empty
        val mode = block.firstNotNullOfOrNull { MODE.find(it)?.groupValues?.get(1) } ?: return VoipCallCandidates.Mode.Unread
        if (mode != "MODE_IN_COMMUNICATION") return VoipCallCandidates.Mode.Empty
        val uid = block.firstNotNullOfOrNull { UID.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: return VoipCallCandidates.Mode.Unread
        return if (uid >= APP_UID_START) VoipCallCandidates.Mode.Owner(uid) else VoipCallCandidates.Mode.Empty
    }
}
