/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * When the app may KEEP a delivered stale recorder's binder for the sideload hand-over (W5 G04-D2 §1.1): only with a positive G13 proof, an
 * EQUAL install secret, or an absent one with a matching fallback launch record. A stale recorder with neither (a foreign shell-uid "recorder")
 * is never kept and never given a nonce (`HO_SKIP(UNPROVEN)`).
 */
internal object StaleHandleProof {
    fun shouldKeep(
        verdict: TrustVerdict, equalSecret: Boolean, recordMatches: Boolean, hostApk: String?, installedApk: String?,
    ): Boolean {
        if (verdict is TrustVerdict.Refuse) return false
        if (hostApk.isNullOrEmpty() || installedApk.isNullOrEmpty() || hostApk == installedApk) return false
        return equalSecret || recordMatches
    }

    /**
     * A HANDOVER successor is accepted only with the equal secret (or the fallback record transfer) AND an EXTRA_HOST_APK that is present and
     * equal to the installed apk (absent = refuse: a new path, no lifetime pair can lose it).
     */
    fun handoverArrivalOk(equalSecret: Boolean, recordTransfer: Boolean, hostApk: String?, installedApk: String?): Boolean =
        (equalSecret || recordTransfer) && !hostApk.isNullOrEmpty() && hostApk == installedApk
}
