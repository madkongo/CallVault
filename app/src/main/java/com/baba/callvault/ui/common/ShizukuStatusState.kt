/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.baba.callvault.server.ShizukuStatusRead
import com.baba.callvault.server.ShizukuStatusReading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The Shizuku status, produced off the main thread (BabApps #505). Starts as [ShizukuStatusReading.Checking]; a hung server ends as
 * [ShizukuStatusReading.NotAnswering], never an ANR. Re-read whenever one of [keys] changes.
 */
@Composable
fun rememberShizukuStatusReading(vararg keys: Any?): State<ShizukuStatusReading> {
    val context = LocalContext.current.applicationContext
    return produceState<ShizukuStatusReading>(ShizukuStatusReading.Checking, *keys) {
        value = withContext(Dispatchers.IO) { ShizukuStatusRead.read(context) }
    }
}
