/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.data.LastRunVersion
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The start-screen gate (G17-C, design W3-G17 §14.1 "root screen gate", design review r2 M5-5): every activity reads it, on IO,
 * before it draws anything that could reach a database. NEWER draws the "newer data" card instead of the app, so no ViewModel ever
 * meets a refused database (DatabaseWorkersGuardTest holds every manifest activity to this).
 */
object NewerDataGate {

    sealed interface State {
        /** Still reading (one read-only open per database, once per process). The window background shows meanwhile. */
        data object Checking : State
        data object Usable : State
        data class Newer(val dbs: Map<SchemaGuard.Db, SchemaGuard.Verdict.Newer>, val savedBy: String?) : State
    }

    /** The verdict on IO. [savedBy] defaults to the newest CallVault that ever opened the data ([LastRunVersion]). */
    suspend fun read(context: Context, savedBy: String? = null): State = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val newer = runCatchingSuspend { SchemaGuard.newer(app) }.getOrDefault(emptyMap())
        stateOf(newer, savedBy ?: if (newer.isEmpty()) null else LastRunVersion.name(app))
    }

    fun stateOf(newer: Map<SchemaGuard.Db, SchemaGuard.Verdict.Newer>, savedBy: String?): State =
        if (newer.isEmpty()) State.Usable else State.Newer(newer, savedBy)
}
