/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.impl.model.WorkSpec
import java.util.UUID

// WorkManager is strictly pinned to 2.10.0 and ForegroundServiceStopTest (T17) checks the resolved version.
@SuppressLint("RestrictedApi")
internal object WorkManagerInternals {
    /** Return the original object as an opaque identity token. A wrapper would break the per-run identity check. */
    fun runningSpec(context: Context, id: UUID): Any? {
        val workManager = try {
            androidx.work.impl.WorkManagerImpl.getInstance(context.applicationContext)
        } catch (e: IllegalStateException) {
            throw ForegroundServiceStop.SeamMissing(e)
        }
        return workManager.processor.getRunningWorkSpec(id.toString())
    }

    fun hasConstraints(spec: Any): Boolean = (spec as WorkSpec).hasConstraints()

    fun instanceUp(): Boolean = androidx.work.impl.foreground.SystemForegroundService.getInstance() != null
}
