/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.MiscLines
import org.json.JSONObject

/**
 * The held-run store (G10 §4.2): runs held back for a metered network ([HoldReason.MOBILE_DATA], review R23, audit #16), a
 * call, a hot phone or Battery Saver (G10-C), kept so the event that ends the hold can start them at once.
 *
 * Such a run used to return "retry", which waits out WorkManager's back-off: up to five hours, whatever the switch said
 * meanwhile. Now it is parked as a one-time request whose network rule follows the switch AT THAT TIME (Wi-Fi only while it
 * is off), and this remembers what is needed to build the same request again when the switch changes.
 *
 * One entry per (recording, kind): a tap and an after-call run of the same recording are two records (G10-C K3), and the
 * queue drain has a key of its own. Its own SharedPreferences file, read from a worker or the settings screen alike. Entries
 * are small and removed when the run starts. A record from an older build has no hold reason: it reads as MOBILE_DATA,
 * the only reason those builds held for, and keeps the key it was written under ([Parked.storageKey]).
 */
internal object TranscriptionParking {

    private const val TAG = "CV:TranscriptionParking"
    private const val FILE = "cv_transcription_parked"
    private const val QUEUE_KEY = "queue"

    /** Why a run is held (G10 §4.2): each has its own release (TranscriptionHolds). */
    enum class HoldReason {
        MOBILE_DATA, CALL, HOT, SAVER,

        /** No speech model on the phone and no usable cloud engine (BabApps #576); released by the model arriving or the engine being set up. */
        MODEL,
    }

    /** What a run needs to be built again: the inputs [TranscriptionScheduler] puts on a named request. */
    data class Parked(
        val displayName: String?,
        val language: String?,
        val userRequested: Boolean,
        val service: String?,
        val afterCall: Boolean,
        /** The delete-stamp sequence the request carried (G10 §2.7): kept through the parking, never re-read. Null = absent. */
        val requestSeq: Long? = null,
        val requestSeqUnread: Boolean = false,
        val holdReason: HoldReason = HoldReason.MOBILE_DATA,
        /** When it was held (wall clock, an age bound only: the stale-signal re-check); null for a network parking. */
        val heldAtMs: Long? = null,
        /** When a still-held line was last written for it (once an hour, r1 M3); null before the first. */
        val toldAtMs: Long? = null,
        /** The key it was read under, when read from the file (an older after-call record is under `n:`); null = derived. */
        val storageKey: String? = null,
        /** The call is only in Drive (G10 §7.5): the rebuilt request keeps the Drive network rule and its run downloads the call. */
        val driveOnly: Boolean = false,
    ) {
        /**
         * One run per recording and kind, whatever its language or engine: asking again for the same call replaces it. A
         * tap (and every record from an older build) is `n:<name>`, a new after-call record `a:<name>` (K3).
         */
        val key: String get() = storageKey ?: keyOf(displayName, afterCall)
    }

    fun keyOf(displayName: String?, afterCall: Boolean): String =
        displayName?.let { (if (afterCall) AFTER_CALL_PREFIX else TAP_PREFIX) + it } ?: QUEUE_KEY

    /** Every key a record of [displayName] can have (the tap's, the after-call run's), for a per-recording cancel. */
    fun keysFor(displayName: String): List<String> = listOf(TAP_PREFIX + displayName, AFTER_CALL_PREFIX + displayName)

    private const val TAP_PREFIX = "n:"
    private const val AFTER_CALL_PREFIX = "a:"

    /** Test seam: the store's preferences (a test makes `commit()` fail, as a full disk does). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var prefsFor: (Context) -> android.content.SharedPreferences = { context ->
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun prefs(context: Context) = prefsFor(context)

    /**
     * Writes the record. True only when it is durable: false (and an always-on line) when the commit or the append was refused, so the
     * caller keeps the run instead of reporting a hold that a restart would lose (BabApps #576 H1). A run held for the model goes to
     * [ModelHoldLog] (one appended line, however many calls wait); every other hold stays in the preferences file, which stays small.
     */
    fun park(context: Context, parked: Parked): Boolean {
        // The stamp is committed before the record is written: a stamp that could not be kept is a record that is not written (told).
        val stamp = nextStamp(context) ?: return false.also {
            CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_RECORD_NOT_WRITTEN))
        }
        val json = JSONObject()
            .put("name", parked.displayName ?: JSONObject.NULL)
            .put("language", parked.language ?: JSONObject.NULL)
            .put("user", parked.userRequested)
            .put("service", parked.service ?: JSONObject.NULL)
            .put("afterCall", parked.afterCall)
            .put("requestSeq", parked.requestSeq ?: JSONObject.NULL)
            .put("requestSeqUnread", parked.requestSeqUnread)
            .put("holdReason", parked.holdReason.name)
            .put("heldAtMs", parked.heldAtMs ?: JSONObject.NULL)
            .put("toldAtMs", parked.toldAtMs ?: JSONObject.NULL)
            .put("driveOnly", parked.driveOnly)
            // Which of two records of one key is newer (the old place and the log can both hold one for a while).
            .put(WRITTEN_AT, stamp)
        // Committed: a parked run that a process kill forgets is a run nobody ever starts. Callers are on a worker or IO thread.
        val written = if (parked.holdReason == HoldReason.MODEL) parkInLog(context, parked.key, json) else parkInPrefs(context, parked.key, json)
        if (!written) CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_RECORD_NOT_WRITTEN))
        return written
    }

    private const val WRITTEN_AT = "writtenAt"

    private const val SEQ_FILE = "cv_transcription_parked_seq"
    private const val SEQ_KEY = "seq"
    private val seqLock = Any()

    /** Test seam: the preferences that keep the write sequence (a test makes `commit()` fail, as a full disk does). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var seqPrefsFor: (Context) -> android.content.SharedPreferences = { context ->
        context.applicationContext.getSharedPreferences(SEQ_FILE, Context.MODE_PRIVATE)
    }

    /**
     * The next write stamp: a persisted sequence, read and bumped under [seqLock] and committed before it is used, so it never goes back or
     * repeats, across processes and whatever the wall clock does (round 5, A7). Null when the commit was refused: the value is put back in
     * this process too, and the caller writes nothing.
     */
    private fun nextStamp(context: Context): Long? = synchronized(seqLock) {
        val store = seqPrefsFor(context)
        val seeded = !store.contains(SEQ_KEY)
        // BabApps #576 L3: a phone that ran a branch build has records stamped with the wall clock; the first sequence starts above them.
        val before = if (seeded) seedStamp(context) ?: return null else store.getLong(SEQ_KEY, 0L)
        val next = before + 1
        if (store.edit().putLong(SEQ_KEY, next).commit()) return next
        if (seeded) store.edit().remove(SEQ_KEY).apply() else store.edit().putLong(SEQ_KEY, before).apply()
        AppLogger.w(TAG, "The hold write sequence could not be committed")
        null
    }

    /** Test seam: the wall clock the first sequence is seeded from. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var wallClock: () -> Long = System::currentTimeMillis

    /**
     * The seed of a missing sequence: above every readable stored stamp and the wall clock. Null when the model hold log reads only in part
     * (a stamp may sit in the part not read): the caller writes no record and says so.
     */
    private fun seedStamp(context: Context): Long? {
        val inLog = ModelHoldLog.readWhole(context) ?: return null
        val inPrefs = prefs(context).all.values.mapNotNull { it as? String }
        val stored = (inPrefs + inLog.values).maxOfOrNull(::writtenAtOf) ?: 0L
        return maxOf(stored, wallClock())
    }

    private fun writtenAtOf(raw: String): Long = runCatching { JSONObject(raw).optLong(WRITTEN_AT, 0L) }.getOrDefault(0L)

    /** Keys whose record moved out of the model log but whose old line there could not be removed yet (this process): tried again. */
    private val tombstonePending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun retryTombstones(context: Context) {
        if (tombstonePending.isEmpty()) return
        val keys = tombstonePending.toList()
        if (ModelHoldLog.remove(context, keys)) tombstonePending.removeAll(keys.toSet())
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        tombstonePending.clear()
        wallClock = System::currentTimeMillis
    }

    private fun parkInPrefs(context: Context, key: String, json: JSONObject): Boolean {
        val store = prefs(context)
        val before = store.getString(key, null)
        val committed = store.edit().putString(key, json.toString()).commit()
        if (!committed) {
            // The disk refused it, but the in-process copy of the store took the change: put it back, so this process does not believe in
            // a hold that a restart would lose.
            val restore = store.edit()
            if (before == null) restore.remove(key) else restore.putString(key, before)
            restore.apply()
            return false
        }
        // A record that moved from a model hold to another reason leaves the log, so it is not read twice. The new record is on disk, so
        // this is a hold whatever the tombstone does: a failed one is told, kept to be tried again, and the newer record is the one read.
        if (!ModelHoldLog.remove(context, listOf(key))) {
            tombstonePending += key
            CallEndLog.record(context, SafeLine.of(MiscLines.TRANSCRIPTION_HOLD_TOMBSTONE_PENDING))
        }
        return true
    }

    private fun parkInLog(context: Context, key: String, json: JSONObject): Boolean {
        if (!ModelHoldLog.put(context, key, json)) return false
        // The log's record is the newest now: a removal of the older line that was still to be retried must not remove it.
        tombstonePending -= key
        // An older build's record of the same run is replaced, not duplicated. Its removal failing leaves two records of one run, and the
        // release of either queues the same unique work: reported as written (the hold is durable), the leftover is removed by the next clear.
        if (!removeFromPrefs(context, setOf(key))) CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_RECORD_NOT_REMOVED))
        return true
    }

    /**
     * Removes every record of the same run as [parked]: the same recording and kind (or the queue drain), under whichever
     * key it was written (an older after-call record is under `n:`). The worker's own clear when it starts.
     */
    fun clearRun(context: Context, parked: Parked): Boolean {
        val same = all(context).filter { it.displayName == parked.displayName && it.afterCall == parked.afterCall }
        val keys = (same.map { it.key } + parked.key).toSet()
        return remove(context, keys)
    }

    /**
     * Every record: the preferences file's (every reason but a model hold, and an older build's model holds) and the model hold log's. A key
     * present in both places has two records (a hold that moved, whose old copy could not be removed yet): the newer one is read.
     */
    fun all(context: Context): List<Parked> {
        retryTombstones(context)
        val inPrefs = prefs(context).all.mapNotNull { (key, raw) -> (raw as? String)?.let { key to it } }.toMap()
        val inLog = ModelHoldLog.readAll(context)
        val fromPrefs = inPrefs.filter { (key, raw) -> key !in inLog || writtenAtOf(raw) > writtenAtOf(inLog.getValue(key)) }
        val fromLog = inLog.filter { (key, raw) -> key !in inPrefs || writtenAtOf(raw) >= writtenAtOf(inPrefs.getValue(key)) }
        return fromPrefs.mapNotNull { (key, raw) -> parse(key, raw) } + fromLog.mapNotNull { (key, raw) -> parse(key, raw) }
    }

    private fun parse(key: String, raw: String?): Parked? = runCatching {
        val json = JSONObject(raw!!)
        val name = json.optString("name").takeIf { !json.isNull("name") && it.isNotEmpty() }
        val afterCall = json.optBoolean("afterCall", false)
        Parked(
            displayName = name,
            language = json.optString("language").takeIf { !json.isNull("language") && it.isNotEmpty() },
            userRequested = json.optBoolean("user", false),
            service = json.optString("service").takeIf { !json.isNull("service") && it.isNotEmpty() },
            afterCall = afterCall,
            // A record parked by an older build has none: absent, which is 0 (r3 R3-2).
            requestSeq = if (json.has("requestSeq") && !json.isNull("requestSeq")) json.getLong("requestSeq") else null,
            requestSeqUnread = json.optBoolean("requestSeqUnread", false),
            // An older build's record has none: MOBILE_DATA, the only reason it held for. An unknown name too.
            holdReason = json.optString("holdReason").let { r -> HoldReason.entries.firstOrNull { it.name == r } } ?: HoldReason.MOBILE_DATA,
            heldAtMs = if (json.has("heldAtMs") && !json.isNull("heldAtMs")) json.getLong("heldAtMs") else null,
            toldAtMs = if (json.has("toldAtMs") && !json.isNull("toldAtMs")) json.getLong("toldAtMs") else null,
            // Only when it differs from the derived key (an older after-call record under `n:`).
            storageKey = key.takeIf { it != keyOf(name, afterCall) },
            // A record from an older build has none: not Drive-only (it could not be held as one).
            driveOnly = json.optBoolean("driveOnly", false) && name != null,
        )
    }.onFailure { AppLogger.w(TAG, "Dropped an unreadable parked run ($key): ${it.message}") }.getOrNull()

    /**
     * Removes the record under [key]. True only when the removal is on disk. A refused commit is told in the always-on log and the
     * record stays in this process too (it is still on disk, and a restart would read it): nothing here believes a record is gone
     * that is not, so the next release finds it again (BabApps #576 H1).
     */
    fun clear(context: Context, key: String): Boolean = remove(context, setOf(key))

    private fun remove(context: Context, keys: Set<String>): Boolean {
        var removed = removeFromPrefs(context, keys)
        if (ModelHoldLog.remove(context, keys)) tombstonePending -= keys else removed = false
        if (!removed) CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_RECORD_NOT_REMOVED))
        return removed
    }

    /** The preferences file's part of a removal; a refused commit puts the records back in this process's view. */
    private fun removeFromPrefs(context: Context, keys: Set<String>): Boolean {
        val store = prefs(context)
        val inPrefs = keys.filter { store.contains(it) }
        if (inPrefs.isEmpty()) return true
        val before = inPrefs.mapNotNull { key -> store.getString(key, null)?.let { key to it } }
        val edit = store.edit()
        inPrefs.forEach(edit::remove)
        if (edit.commit()) return true
        val restore = store.edit()
        before.forEach { (key, raw) -> restore.putString(key, raw) }
        restore.apply()
        return false
    }
}
