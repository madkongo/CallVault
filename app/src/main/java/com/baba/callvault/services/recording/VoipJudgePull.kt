/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * A fresh recorder binder, told to the normal-mode judge (BabApps #579): a candidate that waits in its slow phase is judged now instead
 * of at the end of its wait. The same one-slot hook shape as [VoipStartRecovery.onRecorderReady]; the detector sets it in `start()` and
 * clears it in `stop()`. Called from the app's ready step for every fresh binder, standalone and Shizuku alike, right after
 * [VoipStartRecovery.recorderConnected]. A binder that arrives before the detector started finds no hook: the judge's own flat 10 s wait
 * for a missing host covers it.
 */
object VoipJudgePull {
    @Volatile var onHostConnected: (() -> Unit)? = null

    /** A detector that stops clears the hook only when it is still its own: one that started after it keeps its hook. */
    fun clearIfMine(mine: () -> Unit) {
        if (onHostConnected === mine) onHostConnected = null
    }

    /** Non-blocking: the detector's hook only posts to its own looper. */
    fun hostConnected() {
        onHostConnected?.invoke()
    }
}
