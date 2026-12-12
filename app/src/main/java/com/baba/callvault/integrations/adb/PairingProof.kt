/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.NotificationManager
import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines

/**
 * When a pairing counts as real, and when a refusal counts against it (BabApps G04-C: #399, N2-102, #405 root).
 *
 * - **Proven only by a connect.** `pair()` returning true is a claim: [noteClaimed] records it as unproven. The flag `adb_paired` is set
 *   only by a connect that worked (every connect site calls `setAdbPaired(true)`, which also settles the claim).
 * - **A refusal counts only against a pairing that was proven** ([judgeRefusal]). Before that it is "not paired yet", which is the
 *   normal state of a first setup and says nothing about Android having forgotten us.
 * - **A recorder that is connected outranks a refusal.** A side connect (the updater, the report collector, the permissions screen,
 *   Shizuku's restarter) that is refused while a recorder runs proves nothing about the pairing the recorder used.
 * - **A recorder binder arriving, by any path, clears the count** ([onRecorderBinderArrived]): a recorder is running, so the pairing works
 *   or was never needed. A real loss comes back by count at the next connect that is refused with no recorder up.
 */
object PairingProof {
    private val TAG = SetupTag.ADB_PAIRING

    /** What a pairing refusal at connect time means. */
    enum class RefusalVerdict { COUNT, NOT_PAIRED_YET, RECORDER_CONNECTED }

    fun judgeRefusal(provenPaired: Boolean, recorderConnected: Boolean): RefusalVerdict = when {
        !provenPaired -> RefusalVerdict.NOT_PAIRED_YET
        recorderConnected -> RefusalVerdict.RECORDER_CONNECTED
        else -> RefusalVerdict.COUNT
    }

    /** `pair()` returned true. The paired flag is NOT set: a connect has to prove it. */
    fun noteClaimed(context: Context) {
        AppPreferences(context).setAdbPairedUnproven(true)
        SetupLog.i(TAG, SafeLine.of(SetupLines.PROOF_CLAIMED))
    }

    /** One `AdbPairingRequiredException` from a Wireless-debugging connect: counted, or said and left. */
    fun recordRefusal(context: Context, recorderConnected: Boolean) {
        when (judgeRefusal(AppPreferences(context).isAdbPaired(), recorderConnected)) {
            RefusalVerdict.COUNT -> PairingLoss.recordRefusal(context)
            RefusalVerdict.NOT_PAIRED_YET -> SetupLog.i(TAG, SafeLine.of(SetupLines.PROOF_NOT_PAIRED_YET))
            RefusalVerdict.RECORDER_CONNECTED -> SetupLog.i(TAG, SafeLine.of(SetupLines.PROOF_RECORDER_UP))
        }
    }

    /** Any recorder binder arrived (connect, hand-over or Shizuku): the count is wiped, a "pairing lost" notice is taken down. */
    fun onRecorderBinderArrived(context: Context?) {
        if (context == null) {
            SetupLog.w(TAG, SafeLine.of(SetupLines.PROOF_BINDER_NO_CONTEXT))
            return
        }
        val before = AppPreferences(context).getPairingRefusals()
        PairingLoss.recordConnected(context) // clears the count and notice 4719 (and says so when it was lost)
        if (before > 0) SetupLog.i(TAG, SafeLine.of(SetupLines.PROOF_BINDER_ARRIVED, Arg.count(before)))
        cancelPairingNotice(context)
    }

    /** Takes down notice 4712 (the pairing service's result) once it has no use. Never while the service itself is running. */
    fun cancelPairingNotice(context: Context) {
        if (AdbPairingService.active) return
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(AdbPairingService.NOTIFICATION_ID) }
    }
}
