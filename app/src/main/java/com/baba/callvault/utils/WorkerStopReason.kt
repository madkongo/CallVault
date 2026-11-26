/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.os.Build
import androidx.work.ListenableWorker

/** What [stopReason] returns below Android 12, where WorkManager has no stop reason to give. */
const val STOP_REASON_UNAVAILABLE = -1

/**
 * [ListenableWorker.getStopReason] exists from API 31 and minSdk is 30, so a bare read is a NewApi lint error and a
 * NoSuchMethodError on Android 11. Every worker reads it through here.
 */
fun ListenableWorker.workerStopReason(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason else STOP_REASON_UNAVAILABLE
