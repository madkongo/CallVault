/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.data.DataRestore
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

        /** Every state that draws a card instead of the app. */
        sealed interface Card : State

        data class Newer(val dbs: Map<SchemaGuard.Db, SchemaGuard.Verdict.Newer>, val savedBy: String?) : Card

        /** r2 M2/M3: a database is HELD (an interrupted step, or it could not be opened). Refused and kept, never a crash. */
        data class Held(val dbs: Set<SchemaGuard.Db>) : Card

        /**
         * The restore path: data put aside earlier that this build can read. [corrupt]: one was set aside because it was damaged.
         * [staged] (r3): databases whose restore waits for the next start, which "Restart now" can bring sooner.
         */
        data class Offer(val offers: List<DataRestore.Offer>, val corrupt: Boolean, val staged: Set<SchemaGuard.Db> = emptySet()) : Card
    }

    /**
     * The verdict on IO. A database the pre-read could not judge is opened for real first (r2 M3, [SchemaGuard.settle]), so a newer
     * file the pre-read missed shows this card on every launch instead of crashing a screen. [savedBy] defaults to the newest
     * CallVault that ever opened the data ([LastRunVersion]).
     */
    suspend fun read(context: Context, savedBy: String? = null): State = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        runCatchingSuspend { SchemaGuard.settle(app) }
        val refused = runCatchingSuspend { SchemaGuard.refused(app) }.getOrDefault(emptyMap())
        val held = refused.filterValues { it is SchemaGuard.Verdict.Held }.keys
        if (held.isNotEmpty()) return@withContext State.Held(held)
        val newer = refused.mapNotNull { (db, v) -> (v as? SchemaGuard.Verdict.Newer)?.let { db to it } }.toMap()
        if (newer.isNotEmpty()) return@withContext stateOf(newer, savedBy ?: LastRunVersion.name(app))
        val offers = runCatchingSuspend { DataRestore.offers(app) }.getOrDefault(emptyList())
        if (offers.isEmpty()) return@withContext State.Usable
        val untold = runCatchingSuspend { DataRestore.untoldCorrupt(app) }.getOrDefault(emptySet())
        val staged = runCatchingSuspend { DataRestore.staged(app) }.getOrDefault(emptySet())
        State.Offer(offers, corrupt = offers.any { it.base in untold }, staged = staged)
    }

    fun stateOf(newer: Map<SchemaGuard.Db, SchemaGuard.Verdict.Newer>, savedBy: String?): State =
        if (newer.isEmpty()) State.Usable else State.Newer(newer, savedBy)
}
