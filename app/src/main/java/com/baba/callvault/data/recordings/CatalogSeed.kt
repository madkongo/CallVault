/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the catalog still has to be seeded from the folders, and the decision a list load takes (G16 §3.3, #386, H3, BabApps #446).
 *
 * The state is `catalog_meta.seed_state` in recordings.db, so it lives and dies with the rows it describes: a destructive fallback, a
 * corrupt-database recreate, `pm clear` or a reinstall remove it too, and the next list load seeds again. **A missing row reads NONE,
 * whatever the row count** (r3 N7): rows written after a recreate (a call, a rescan) must not stop the seed, and the seed's
 * insert-ignore keeps them. Only the v8 migration writes DONE without a seed (an upgraded install with rows); otherwise only the seed
 * worker writes it, after every folder part was read.
 *
 * **G11's hook.** [seeding] is true while the state is STARTED. G11-B's empty-state input reads it and shows "Finding your recordings…"
 * (`R.string.home_finding_recordings`); G16 does not edit Home's empty-state block (M12).
 */
object CatalogSeed {

    private const val TAG = "CV:CatalogSeed"

    /** The `catalog_meta` key. */
    const val KEY = "seed_state"

    enum class State { NONE, STARTED, DONE }

    /** What a list load decided (T9). */
    enum class Decision { SEED, RESUME, NOTHING, UNKNOWN }

    private val _seeding = MutableStateFlow(false)

    /** True while the seed state is STARTED: the folders are being walked into the catalog. */
    val seeding: StateFlow<Boolean> = _seeding.asStateFlow()

    /** The seed state; a missing row, or a value this build does not know, is NONE. Throws when the database cannot be read. */
    internal suspend fun stateOf(db: RecordingDatabase): State {
        val raw = db.catalogMetaDao().value(KEY) ?: return State.NONE
        return State.entries.firstOrNull { it.name == raw } ?: State.NONE
    }

    internal suspend fun write(db: RecordingDatabase, state: State, now: Long = System.currentTimeMillis()) {
        db.catalogMetaDao().put(CatalogMetaEntry(KEY, state.name, now))
        _seeding.value = state == State.STARTED
    }

    /**
     * T9: NONE → write STARTED and [enqueue] (a seed); STARTED → [enqueue] again (KEEP resumes the one that is there, or starts one
     * after a kill); DONE → nothing. An unreadable state decides nothing; the next list load asks again.
     */
    internal suspend fun decide(db: RecordingDatabase, enqueue: () -> Unit): Decision {
        val state = try {
            stateOf(db)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "The seed state could not be read (${e.javaClass.simpleName}); nothing decided this time")
            return Decision.UNKNOWN
        }
        return when (state) {
            State.NONE -> {
                write(db, State.STARTED)
                enqueue()
                Decision.SEED
            }
            State.STARTED -> {
                _seeding.value = true
                enqueue()
                Decision.RESUME
            }
            State.DONE -> {
                _seeding.value = false
                Decision.NOTHING
            }
        }
    }

    /**
     * Called by every list load, in place of the old inline seed: decides, and enqueues [CatalogSeedWorker] when it must. Never throws:
     * a failed write is logged and decides nothing (the state stays as it was, so the next list load asks again).
     */
    suspend fun onListLoad(context: Context): Decision = try {
        decide(RecordingDatabase.get(context)) { CatalogSeedWorker.enqueue(context) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "The seed decision failed (${e.javaClass.simpleName}); the next list load tries again")
        Decision.UNKNOWN
    }

}
