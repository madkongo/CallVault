/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.annotation.SuppressLint
import androidx.work.ListenableWorker

/**
 * [ListenableWorker.getStopReason] is a WorkManager field (`mStopReason`) that WorkManager's own cancel path sets on every API
 * level; only the SDK's lint annotation says API 31. It is also what the old Android 11 `NoSuchMethodError` fear got wrong: the
 * method is in the WorkManager library, not in the framework. Reading it on API 30 is therefore safe, and a cancel there must
 * still read as "cancelled by the app" (ModelTransferWorker deletes its partial backup on that).
 */
@SuppressLint("NewApi") // the method is WorkManager's own (field mStopReason, set on every API level), not a framework call
fun ListenableWorker.workerStopReason(): Int = stopReason
