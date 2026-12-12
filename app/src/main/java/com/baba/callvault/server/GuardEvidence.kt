/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The evidence line the app reads to tell the user "your side was stopped to keep the call working" (BabApps #522). The guard's give-up has its own
 * line and always wins over the contention check's, so a "kept re-taking" line written first can never hide a yield.
 */
internal object GuardEvidence {
    /** The yielded line for a guard give-up: [cause] is the real reason (GUARD_GAVE_UP, QUIRK or NO_LIST), [retakes] the real re-take count. */
    fun line(cause: A11yWord, atMs: Long, retakes: Int): String =
        MicYield.evidenceLine(MicYield.ClientState(cause.name, "MIC", true), atMs, retakes, 0, MicYield.Action.YIELD)

    /** The one line the capture health carries: the give-up's when there is one, else the contention check's. */
    fun pick(contention: String, giveUp: String): String = giveUp.ifEmpty { contention }
}
