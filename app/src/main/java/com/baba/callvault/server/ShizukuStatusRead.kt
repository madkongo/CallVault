/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag

/** What a screen knows about Shizuku (BabApps #505): not yet read, read, or the server did not answer in time. */
sealed class ShizukuStatusReading {
    /** The read has not come back yet; the screen says "checking". */
    object Checking : ShizukuStatusReading()

    /** A hung, silent or unreadable server. UNKNOWN, never "not running": the screen says it does not answer. */
    object NotAnswering : ShizukuStatusReading()

    data class Known(val status: ShizukuStatus) : ShizukuStatusReading()
}

/**
 * The Shizuku status for the screens, read on a bounded worker. `Shizuku.pingBinder()` and `checkSelfPermission()` are binder
 * transactions: on a hung server they block for as long as it is hung, and a screen that read them while composing blocked the main
 * thread (BabApps #505, ANR). Callers run this off the main thread; it never returns later than the cap plus the queue wait.
 */
internal object ShizukuStatusRead {

    const val CAP_MS = 1_500L

    /** Test seam: the read itself. */
    @Volatile internal var reader: (Context) -> ShizukuStatus = { RecorderBackend.shizukuStatus(it) }

    fun read(context: Context): ShizukuStatusReading =
        when (val r = BoundedCall.run(BoundedName.SHIZUKU_STATUS, CAP_MS, log = { SetupLog.w(SetupTag.SHIZUKU_BACKEND, it) }, queueMs = CAP_MS) { reader(context) }) {
            is BoundedResult.Done -> ShizukuStatusReading.Known(r.value)
            else -> ShizukuStatusReading.NotAnswering
        }

    /** Whether a server answers: true only on a positive answer within the cap. */
    fun isRunning(context: Context): Boolean = (read(context) as? ShizukuStatusReading.Known)?.status?.let { it != ShizukuStatus.NOT_RUNNING && it != ShizukuStatus.NOT_INSTALLED } == true
}
