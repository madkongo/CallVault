/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.room.withTransaction
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.CatalogMetaEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the catalog still has to be seeded from the folders, and the decision a list load takes (G16 §3.3, #386, H3, BabApps #446).
 *
 * The state is `catalog_meta.seed_state` in recordings.db, so it lives and dies with the rows it describes: the user's set-aside of a
 * newer file (G17-C, which replaced the destructive fallback), a corrupt-database recreate, `pm clear` or a reinstall remove it too, and the next list load seeds again. **A missing row reads NONE,
 * whatever the row count** (r3 N7): rows written after a recreate (a call, a rescan) must not stop the seed, and the seed's
 * insert-ignore keeps them. Only the v8 migration writes DONE without a seed (an upgraded install with rows); otherwise only the seed
 * worker writes it, after every folder part was read.
 *
 * **Cost (round 2, M1).** A list load restarts a STARTED seed only when its last run started over [RESTART_FLOOR_MS] ago
 * (`seed_attempted_at`). A seed that gave up after its 5 runs (a folder part never readable) waits, recorded as `seed_gave_up_for` with
 * the folder setting it gave up on, until that setting changes or the user pulls to refresh ([onPull]).
 *
 * **G11's hook.** [seeding] is true while the state is STARTED and the seed has not given up; it is read back from catalog_meta by the
 * first list load after a cold start ([decide] / [restore]), before that load returns any rows. G11-B's empty-state input reads it and
 * shows "Finding your recordings…" (`R.string.home_finding_recordings`); G16 does not edit Home's empty-state block (M12).
 */
object CatalogSeed {

    private const val TAG = "CV:CatalogSeed"

    /** The `catalog_meta` keys: the state, when the last run started, and the folder setting a seed gave up on. */
    const val KEY = "seed_state"
    const val KEY_ATTEMPTED = "seed_attempted_at"
    const val KEY_GAVE_UP = "seed_gave_up_for"
    const val KEY_TRIES = "seed_tries"

    /** A list load restarts a STARTED seed at most this often. */
    const val RESTART_FLOOR_MS = 60 * 60_000L

    /** A give-up holds for this long; then the next list load starts a new episode with its tries (round 3, R2-M1: never for good). */
    const val GIVE_UP_EXPIRES_MS = 24 * 60 * 60_000L

    enum class State { NONE, STARTED, DONE }

    /** What a list load decided (T9). WAITING: STARTED, but its last run is under an hour old. GAVE_UP: waits for a change or a pull. */
    enum class Decision { SEED, RESUME, WAITING, GAVE_UP, NOTHING, UNKNOWN }

    private val _seeding = MutableStateFlow(false)

    /** True while the seed state is STARTED and the seed has not given up: the folders are being walked into the catalog. */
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

    /** The folder setting a seed is about: the target and both folders. A seed that gave up retries when this changes. */
    fun folderKey(context: Context): String {
        val prefs = AppPreferences(context)
        return "${prefs.getStorageTarget().key}|${prefs.getRecordingFolderUri()}|${prefs.getDriveFolderUri()}"
    }

    /**
     * T9, with round 2's floors: NONE → write STARTED and [enqueue] (a seed); STARTED → [enqueue] again only if the seed has not given up
     * on [folderKey] and its last run started at least [RESTART_FLOOR_MS] before [now] (a start stamped in the future has an unknown
     * age and does not hold it back); DONE → nothing. An unreadable state decides nothing; the next list load asks again.
     *
     * The read and the write are ONE transaction, so two list loads cannot both see NONE, and a list load cannot write STARTED over the
     * worker's DONE (round 2, Kotlin L3); the worker's DONE is written in its own transaction ([markDone]).
     */
    internal suspend fun decide(
        db: RecordingDatabase,
        folderKey: String = "",
        now: Long = System.currentTimeMillis(),
        enqueue: () -> Unit,
    ): Decision {
        val decision = try {
            db.withTransaction { decideLocked(db, folderKey, now) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val errorClass = e.javaClass.simpleName
            AppLogger.w(TAG, "The seed state could not be read ($errorClass); nothing decided this time")
            return Decision.UNKNOWN
        }
        _seeding.value = decision == Decision.SEED || decision == Decision.RESUME || decision == Decision.WAITING
        if (decision == Decision.SEED || decision == Decision.RESUME) enqueue()
        return decision
    }

    private suspend fun decideLocked(db: RecordingDatabase, folderKey: String, now: Long): Decision {
        val meta = db.catalogMetaDao()
        return when (stateOf(db)) {
            State.NONE -> {
                meta.put(CatalogMetaEntry(KEY, State.STARTED.name, now))
                Decision.SEED
            }
            State.STARTED -> {
                val gaveUp = meta.entry(KEY_GAVE_UP)
                if (gaveUp != null) {
                    // Holds only for the same folder setting and for under a day (a give-up stamped in the future has an unknown
                    // age and holds nothing); otherwise a new episode starts, with its own tries.
                    val holds = gaveUp.value == folderKey && gaveUp.updatedAt <= now && now - gaveUp.updatedAt < GIVE_UP_EXPIRES_MS
                    if (holds) return Decision.GAVE_UP
                    meta.delete(KEY_GAVE_UP)
                    meta.delete(KEY_TRIES)
                    return Decision.RESUME
                }
                val attempted = meta.value(KEY_ATTEMPTED)?.toLongOrNull()
                if (attempted != null && attempted <= now && now - attempted < RESTART_FLOOR_MS) Decision.WAITING else Decision.RESUME
            }
            State.DONE -> Decision.NOTHING
        }
    }

    /** Sets [seeding] from catalog_meta without enqueuing anything (a cold start, or the worker's own start). */
    internal suspend fun restore(db: RecordingDatabase, folderKey: String, now: Long = System.currentTimeMillis()) {
        val gaveUp = db.catalogMetaDao().entry(KEY_GAVE_UP)
        val holds = gaveUp != null && gaveUp.value == folderKey && gaveUp.updatedAt <= now && now - gaveUp.updatedAt < GIVE_UP_EXPIRES_MS
        _seeding.value = stateOf(db) == State.STARTED && !holds
    }

    /** Counts one failed try of this episode and answers the new count. */
    internal suspend fun countTry(db: RecordingDatabase, now: Long = System.currentTimeMillis()): Int =
        db.withTransaction {
            val n = triesOf(db) + 1
            db.catalogMetaDao().put(CatalogMetaEntry(KEY_TRIES, n.toString(), now))
            n
        }

    /** The counted tries of this seed episode (a run that failed only for lack of a validated network is not one). */
    internal suspend fun triesOf(db: RecordingDatabase): Int = db.catalogMetaDao().value(KEY_TRIES)?.toIntOrNull() ?: 0

    /** A run starts: the restart floor counts from now. */
    internal suspend fun markAttempt(db: RecordingDatabase, now: Long = System.currentTimeMillis()) {
        db.catalogMetaDao().put(CatalogMetaEntry(KEY_ATTEMPTED, now.toString(), now))
    }

    /** The run gave up on [folderKey] (a part never readable after its tries): STARTED stays, nothing restarts it until a change or a pull. */
    internal suspend fun markGaveUp(db: RecordingDatabase, folderKey: String, now: Long = System.currentTimeMillis()) {
        db.catalogMetaDao().put(CatalogMetaEntry(KEY_GAVE_UP, folderKey, now))
        _seeding.value = false
    }

    /** Every part was read: DONE, in one transaction that only moves STARTED forward, and the floors are forgotten. */
    internal suspend fun markDone(db: RecordingDatabase, now: Long = System.currentTimeMillis()) {
        db.withTransaction {
            if (stateOf(db) == State.STARTED) db.catalogMetaDao().put(CatalogMetaEntry(KEY, State.DONE.name, now))
            db.catalogMetaDao().delete(KEY_ATTEMPTED)
            db.catalogMetaDao().delete(KEY_GAVE_UP)
            db.catalogMetaDao().delete(KEY_TRIES)
        }
        _seeding.value = false
    }

    /**
     * Pull-to-refresh, the user's own request: a STARTED seed that gave up or waits for its floor is started now ([enqueue] replaces a
     * queued run). Nothing for NONE (the list load decides that) or DONE.
     */
    internal suspend fun onPull(db: RecordingDatabase, enqueue: () -> Unit) {
        val started = db.withTransaction {
            if (stateOf(db) != State.STARTED) return@withTransaction false
            db.catalogMetaDao().delete(KEY_GAVE_UP)
            db.catalogMetaDao().delete(KEY_ATTEMPTED)
            db.catalogMetaDao().delete(KEY_TRIES)
            true
        }
        if (!started) return
        _seeding.value = true
        enqueue()
    }

    /** [onPull] for the app: never throws. */
    suspend fun onPull(context: Context) {
        try {
            onPull(RecordingDatabase.get(context)) { CatalogSeedWorker.enqueue(context, replace = true) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val errorClass = e.javaClass.simpleName
            AppLogger.w(TAG, "The seed could not be restarted from a pull ($errorClass)")
        }
    }

    /**
     * Called by every list load, in place of the old inline seed: decides, and enqueues [CatalogSeedWorker] when it must. Never throws:
     * a failed write is logged and decides nothing (the state stays as it was, so the next list load asks again).
     */
    suspend fun onListLoad(context: Context): Decision = try {
        decide(RecordingDatabase.get(context), folderKey(context)) { CatalogSeedWorker.enqueue(context) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        val errorClass = e.javaClass.simpleName
        AppLogger.w(TAG, "The seed decision failed ($errorClass); the next list load tries again")
        Decision.UNKNOWN
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        _seeding.value = false
    }

}
