/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.data.getAfterCallUnansweredHours
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.net.toUri
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject

/**
 * The recordings still waiting for a keep-or-delete answer, keyed by display name.
 *
 * Its own SharedPreferences file rather than a table: the entries are few, short-lived, and must be readable
 * from a receiver or a worker in a cold process without opening a database. Every write is a `commit()`, not
 * an `apply()`: the hold is written as the recorder service is being torn down, and an entry lost to process
 * death would let the nightly sweep copy a recording to Drive that the user was about to delete.
 *
 * Holds nothing but what the held hand-offs need; the only contact text in it is the display name key, which
 * is already the file's name on disk. Never throws: a store that cannot be read reads as "nothing held", which
 * fails towards keeping (the pre-feature behaviour) rather than towards losing a recording.
 */
object AfterCallDecisions {

    private const val TAG = "CV:AfterCall"
    private const val PREFS_NAME = "cv_after_call_decisions"

    /** The notification-id counter lives apart, so every key of [PREFS_NAME] is a held display name. */
    private const val IDS_PREFS_NAME = "cv_after_call_ids"
    private const val KEY_LAST_ID = "last_notification_id"

    private const val FIELD_URI = "uri"
    private const val FIELD_MIME = "mime"
    private const val FIELD_ASKED_AT = "askedAt"
    private const val FIELD_VOIP = "voip"
    private const val FIELD_NOTIFICATION_ID = "notificationId"
    private const val FIELD_DELETE_REQUESTED = "deleteRequested"
    private const val FIELD_DISMISSED = "dismissed"
    private const val FIELD_SHOWN_AT = "shownAt"
    private const val FIELD_USER_DELETE_STARTED = "userDeleteStarted"
    private const val FIELD_DRIVE_ROUTED = "driveRouted"
    private const val FIELD_SHOWN_ELAPSED = "shownElapsed"
    private const val FIELD_SHOWN_BOOT = "shownBoot"
    private const val FIELD_SHOWN_HWM = "shownHwm"
    private const val FIELD_UPLOADED_AUDIO = "uploadedAudio"
    private const val FIELD_UPLOADED_SIDECAR = "uploadedSidecar"
    private const val FIELD_TIMEOUT_CLAIMED_AT = "timeoutClaimedAt"
    private const val FIELD_DELETING = "deleting"
    private const val KEY_TIMEOUT_DELETED = "timeout_deleted"
    private const val TIMEOUT_DELETED_KEEP_MS = 48 * 3_600_000L
    private const val TIMEOUT_DELETED_MAX = 40
    /** A claim older than this is a worker that died: it no longer blocks an answer, and a later timeout may claim again. */
    const val CLAIM_TTL_MS = 5 * 60_000L
    private const val KEY_LAST_WALL_SEEN = "last_wall_seen"
    private const val MAX_ID_TRIES = 1000
    private const val MS_PER_HOUR = 3_600_000L

    /** The wall clock the claim reads. A seam so a test can let a claim's [CLAIM_TTL_MS] run out. */
    @androidx.annotation.VisibleForTesting
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /** Serialises read-modify-write between the receiver thread, workers and the finalize coroutine. */
    private val lock = Any()

    /** One recording waiting for its answer. */
    data class Held(
        val displayName: String,
        val uri: Uri,
        val mimeType: String,
        val askedAt: Long,
        val isVoip: Boolean,
        /** Allocated at hold time; the question and its "deleted" notice both use it. */
        val notificationId: Int = AfterCallPolicy.NOTIFICATION_ID_BASE,
        /** Delete was tapped and its Undo window is running: the 24-hour check must delete, never keep. */
        val deleteRequested: Boolean = false,
        /** The question was swiped away; startup does not post it again. */
        val dismissed: Boolean = false,
        /**
         * When the question first reached the user (a notification posted, or the pop-up on screen); 0 when it never did,
         * and for an entry written before this field existed. The 24-hour delete counts from here, never from [askedAt].
         */
        val shownAt: Long = 0L,
        /**
         * The user started a delete of this recording in the app (N2-083): written by the deleter before it touches a copy,
         * cleared when the deleter reports a surviving copy. Only with it may the start-up reconcile read a missing catalog
         * row as "deleted by the user"; without it a missing row is the "died between hold and catalogue" window.
         */
        val userDeleteStarted: Boolean = false,
        /** A Drive copy was queued for this held call at call end (or by the backup switch). Cleared when a not-yet-started copy is cancelled. */
        val driveRouted: Boolean = false,
        /** `elapsedRealtime` and boot count at the first showing; the boot is -1 when unknown (an entry from 2.5.1). */
        val shownElapsed: Long = 0L,
        val shownBoot: Int = -1,
        /** The wall-clock high-water mark when [shownAt] was stamped (see [AfterCallPolicy.validShownAt]). */
        val shownHwm: Long = 0L,
        /** What THIS phone's own upload of the audio / the .json made on Drive during this wait. Null: not uploaded by us, so a timeout never deletes it. */
        val uploadedAudio: UploadId? = null,
        val uploadedSidecar: UploadId? = null,
        /**
         * When the unanswered check claimed this call to delete it (0: not claimed), refreshed each time the claim is confirmed inside the
         * delete lock. While claimed, only the timeout may act on it.
         */
        val timeoutClaimedAt: Long = 0L,
        /**
         * A delete worker passed its in-lock check and is removing files now (round 3): no answer can change the outcome any more, so
         * Keep and Undo are refused, with no time limit. Cleared when that delete does not finish.
         */
        val deleting: Boolean = false,
    ) {
        /** True while a live timeout delete owns this call; a claim past [CLAIM_TTL_MS] is a dead worker's and counts for nothing. */
        fun isClaimed(now: Long = clock()): Boolean = timeoutClaimedAt != 0L && now - timeoutClaimedAt in 0..CLAIM_TTL_MS

        /** True while no answer may act on this call: files are being deleted, or a live timeout claim stands. */
        fun isBusy(now: Long = clock()): Boolean = deleting || isClaimed(now)
    }

    /** Why a delete worker's in-lock check said no (always-on log code). */
    enum class ClaimLost { GONE, ANSWERED, TAKEN, EXPIRED }

    /** The in-lock check's answer: [lost] null means go on, with the claim now stamped [stamp]. */
    data class ClaimCheck(val stamp: Long, val lost: ClaimLost?)

    /** A Drive document as this phone's upload left it: where, how big, and its provider modified time. */
    data class UploadId(val uri: String, val size: Long, val mtime: Long)

    /**
     * Marks [displayName] as waiting for an answer, with a freshly allocated notification id.
     * Returns the stored entry, or null when it could not be stored (the caller then keeps the recording).
     */
    fun hold(
        context: Context,
        displayName: String,
        uri: Uri,
        mimeType: String,
        isVoip: Boolean,
        askedAt: Long = System.currentTimeMillis(),
    ): Held? = runCatching {
        synchronized(lock) {
            observeWall(context, askedAt)
            val held = Held(displayName, uri, mimeType, askedAt, isVoip, allocateNotificationId(context))
            if (write(context, held)) held else null
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not hold a recording for its answer: ${it.message}")
        null
    }

    /** The waiting entry for [displayName], or null when it is not waiting (or cannot be read). */
    fun peek(context: Context, displayName: String): Held? = runCatching {
        prefs(context).getString(displayName, null)?.let { parse(displayName, it) }
    }.getOrNull()

    /** Every waiting entry that can be read. */
    fun all(context: Context): List<Held> = pendingNames(context).mapNotNull { peek(context, it) }

    /**
     * Ends the wait for [displayName] and returns the entry that was waiting, or null when there was none.
     *
     * Read and removed under one lock, so two answers arriving together (the notification and the pop-up, or
     * a tap racing the 24-hour check) cannot both act on the same recording: exactly one gets the entry.
     */
    fun release(context: Context, displayName: String): Held? = releaseInternal(context, displayName, ignoreClaim = false)

    /** [release] for the delete worker that owns the call itself (the timeout's claim, or the explicit delete's [Held.deleting]). */
    internal fun releaseClaimed(context: Context, displayName: String): Held? = releaseInternal(context, displayName, ignoreClaim = true)

    private fun releaseInternal(context: Context, displayName: String, ignoreClaim: Boolean): Held? = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized null
            // A live timeout delete owns the call, or files are being deleted: an answer arriving now loses cleanly (M1, round 3).
            if (!ignoreClaim && held.isBusy()) return@synchronized null
            if (commit(prefs(context)) { remove(displayName) }) held else null
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not release a held recording: ${it.message}")
        null
    }

    /** Sets or clears "Delete was tapped". Returns the updated entry, or null when it is not waiting. */
    fun setDeleteRequested(context: Context, displayName: String, requested: Boolean): Held? = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized null
            if (requested && held.isBusy()) return@synchronized null // the timeout is already deleting it
            if (!requested && held.deleting) return@synchronized null // Undo: too late, the files are being deleted (round 3, gap a)
            val updated = held.copy(deleteRequested = requested)
            if (write(context, updated)) updated else null
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not update a held recording: ${it.message}")
        null
    }

    /**
     * Claims [displayName] for a timeout delete: one compare-and-set under the store lock. Returns the entry when it was waiting, not
     * answered (no Delete tapped) and not claimed by a live worker; null otherwise, and the caller deletes nothing. The claim covers
     * the whole delete (the phone copy and the Drive copy): [release] and a Delete tap refuse while it stands.
     */
    fun claimTimeout(context: Context, displayName: String, now: Long = clock()): Held? = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized null
            if (held.deleteRequested || held.isClaimed(now)) return@synchronized null
            val claimed = held.copy(timeoutClaimedAt = now)
            if (write(context, claimed)) claimed else null
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not claim a held recording for its timeout: ${it.message}")
        null
    }

    /**
     * Gives a claim back (the delete did not finish): the call is waiting again and an answer is honoured. With [stamp], only when the
     * claim is still that one: a second check that took the call over keeps its claim.
     */
    fun unclaimTimeout(context: Context, displayName: String, stamp: Long? = null): Held? = update(context, displayName) {
        if (it.timeoutClaimedAt == 0L || (stamp != null && it.timeoutClaimedAt != stamp)) it else it.copy(timeoutClaimedAt = 0L, deleting = false)
    }

    /**
     * The timeout's check INSIDE the delete lock, right before each delete (round 3, N1). One compare-and-set under the store lock: the
     * call must still be waiting, not answered with Delete, and still claimed by THIS worker ([stamp]). Before the first delete the claim
     * must also be live: a claim that ran out while the worker waited for the lock is given back and nothing is deleted (an answer may
     * have been honoured meanwhile). From the first delete on, [Held.deleting] is set, so Keep is refused for good and the second delete
     * (the Drive copy) needs only the same claim. On success the claim is refreshed and its new stamp returned.
     */
    fun confirmTimeoutClaim(context: Context, displayName: String, stamp: Long, now: Long = clock()): ClaimCheck = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized ClaimCheck(stamp, ClaimLost.GONE)
            if (held.deleteRequested) return@synchronized ClaimCheck(stamp, ClaimLost.ANSWERED)
            if (held.timeoutClaimedAt != stamp) return@synchronized ClaimCheck(stamp, ClaimLost.TAKEN)
            if (!held.deleting && !held.isClaimed(now)) {
                write(context, held.copy(timeoutClaimedAt = 0L))
                return@synchronized ClaimCheck(stamp, ClaimLost.EXPIRED)
            }
            if (write(context, held.copy(timeoutClaimedAt = now, deleting = true))) ClaimCheck(now, null) else ClaimCheck(stamp, ClaimLost.GONE)
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not confirm a timeout claim: ${it.javaClass.simpleName}")
        ClaimCheck(stamp, ClaimLost.GONE)
    }

    /**
     * The explicit Delete's check INSIDE the delete lock (round 3, gap a): the call must still be waiting with Delete tapped (an Undo
     * clears that). On success [Held.deleting] is set, so a later Undo is refused instead of being undone and then deleted.
     */
    fun startExplicitDelete(context: Context, displayName: String): Boolean = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized false
            if (!held.deleteRequested) return@synchronized false
            held.deleting || write(context, held.copy(deleting = true))
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not start a held recording's delete: ${it.javaClass.simpleName}")
        false
    }

    /** The explicit delete did not finish: nothing is being deleted now, so Undo works again. */
    fun endExplicitDelete(context: Context, displayName: String): Held? =
        update(context, displayName) { if (it.deleting) it.copy(deleting = false) else it }

    /** Remembers that the timeout deleted [displayName], so a late Keep can be told so. Kept two days, at most [TIMEOUT_DELETED_MAX] names. */
    fun markTimeoutDeleted(context: Context, displayName: String, now: Long = System.currentTimeMillis()) {
        runCatching {
            synchronized(lock) {
                val ids = ids(context)
                val kept = ids.getStringSet(KEY_TIMEOUT_DELETED, emptySet()).orEmpty()
                    .filter { (it.substringBefore('|').toLongOrNull() ?: 0L).let { at -> now - at in 0..TIMEOUT_DELETED_KEEP_MS } }
                val next = (kept + "$now|$displayName").sortedByDescending { it.substringBefore('|').toLongOrNull() ?: 0L }.take(TIMEOUT_DELETED_MAX)
                commit(ids) { putStringSet(KEY_TIMEOUT_DELETED, next.toSet()) }
            }
        }.onFailure { AppLogger.w(TAG, "Could not remember a timeout delete: ${it.javaClass.simpleName}") }
    }

    /** Whether the timeout deleted [displayName] (within the last two days). */
    fun wasDeletedByTimeout(context: Context, displayName: String, now: Long = System.currentTimeMillis()): Boolean = runCatching {
        ids(context).getStringSet(KEY_TIMEOUT_DELETED, emptySet()).orEmpty().any {
            it.substringAfter('|') == displayName && now - (it.substringBefore('|').toLongOrNull() ?: 0L) in 0..TIMEOUT_DELETED_KEEP_MS
        }
    }.getOrDefault(false)

    /** Sets or clears "the user started a delete in the app" (N2-083). Returns the updated entry, or null when it is not waiting. */
    fun setUserDeleteStarted(context: Context, displayName: String, started: Boolean): Held? =
        update(context, displayName) { if (it.userDeleteStarted == started) it else it.copy(userDeleteStarted = started) }

    /**
     * Records that the question for [displayName] reached the user. Only the FIRST showing counts: a re-post does not
     * move the clock. Returns the entry, or null when it is not waiting.
     */
    fun markShown(
        context: Context,
        displayName: String,
        now: Long = System.currentTimeMillis(),
        elapsed: Long = android.os.SystemClock.elapsedRealtime(),
        boot: Int = bootCount(context),
    ): Held? {
        val hwm = lastWallSeen(context)
        val stamped = update(context, displayName) {
            // Only a VALID first showing is kept: one stamped by a wrong clock (a phone that booted with a past date) is re-stamped (M4).
            if (AfterCallPolicy.validShownAt(it.shownAt, it.askedAt, it.shownHwm, now)) it
            else it.copy(shownAt = now, shownElapsed = elapsed, shownBoot = boot, shownHwm = hwm)
        }
        observeWall(context, now)
        return stamped
    }

    /** The boot counter, or -1 when it cannot be read (then the wall clock decides, which is the safe direction). */
    fun bootCount(context: Context): Int = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", -1)
    }.getOrDefault(-1)

    /** The largest wall time any after-call write or check has seen. 0 when none (or unreadable). */
    fun lastWallSeen(context: Context): Long = runCatching {
        ids(context).getLong(KEY_LAST_WALL_SEEN, 0L)
    }.getOrDefault(0L)

    /** Raises the high-water mark to [now]; never lowers it. */
    fun observeWall(context: Context, now: Long) {
        runCatching {
            val ids = ids(context)
            if (now > ids.getLong(KEY_LAST_WALL_SEEN, 0L)) commit(ids) { putLong(KEY_LAST_WALL_SEEN, now) }
        }.onFailure { AppLogger.w(TAG, "Could not record the clock mark: ${it.javaClass.simpleName}") }
    }

    /** Marks the Drive route as queued (or cancelled). Returns the entry, or null when it is not waiting. */
    fun setDriveRouted(context: Context, displayName: String, routed: Boolean): Held? =
        update(context, displayName) { if (it.driveRouted == routed) it else it.copy(driveRouted = routed) }

    /**
     * Records the Drive document this phone's own upload made for [fileName] (a held call's audio or its `.json`), so a timeout
     * Delete can prove the Drive file is still exactly what we put there. Null: [fileName] belongs to no held call (nothing to do).
     * False: it is held but nothing was stored (bad values, or the write failed): the field stays empty, and an empty field means the
     * timeout keeps the Drive copy.
     */
    fun recordUpload(context: Context, fileName: String, driveUri: String, size: Long, mtime: Long): Boolean? {
        val owner = all(context).firstOrNull { it.displayName == fileName || sidecarNameOf(it.displayName) == fileName } ?: return null
        if (size <= 0L || mtime <= 0L || driveUri.isBlank()) return false
        val id = UploadId(driveUri, size, mtime)
        val isAudio = owner.displayName == fileName
        return update(context, owner.displayName) { if (isAudio) it.copy(uploadedAudio = id) else it.copy(uploadedSidecar = id) } != null
    }

    private fun sidecarNameOf(audioName: String) = com.baba.callvault.system.interop.MetadataSidecar.sidecarNameFor(audioName)

    /** Records that the question was swiped away. Returns the updated entry, or null when it is not waiting. */
    fun setDismissed(context: Context, displayName: String): Held? =
        update(context, displayName) { it.copy(dismissed = true) }

    /**
     * Runs [post] for [displayName] only if, at this moment, its entry still waits for an answer (not answered,
     * not swiped away, no Delete tapped). The check and the post happen under the store lock, so an answer that
     * lands in between cannot be followed by a stale question coming back (C176). Do slow work (the duration
     * read, the title) before calling this, and only the quick notify inside [post].
     * Returns whether [post] ran and finished; a throwing [post] is logged and reads as false.
     */
    fun postIfStillWaiting(context: Context, displayName: String, post: (Held) -> Unit): Boolean = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized false
            if (!AfterCallPolicy.shouldRepostQuestion(held.deleteRequested, held.dismissed)) return@synchronized false
            post(held)
            true
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not post a held recording's question: ${it.message}")
        false
    }

    /**
     * The recording the pop-up should ask about: the oldest one still waiting for an answer. One with Delete
     * tapped is not waiting — it is in its Undo window, and the notification carries that.
     */
    fun nextToAsk(context: Context): Held? = all(context).filterNot { it.deleteRequested }.minByOrNull { it.askedAt }

    /**
     * Follows every change to the waiting set, so the pop-up closes when the notification answers first.
     * SharedPreferences holds listeners weakly: the caller must keep [listener] referenced while registered.
     */
    fun registerListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)

    fun unregisterListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    /** Every display name still waiting. Empty when none are, or the store cannot be read. */
    fun pendingNames(context: Context): Set<String> = runCatching {
        prefs(context).all.keys.toSet()
    }.getOrElse { emptySet() }

    /** Every waiting name, or null when the store cannot be read: UNKNOWN, never "nothing held" (M1). */
    fun pendingNamesOrNull(context: Context): Set<String>? = runCatching { prefs(context).all.keys.toSet() }.getOrNull()

    /**
     * Names no upload may touch. With backup OFF every held call (today's rule); with backup ON only a call whose Delete was tapped
     * (it is on its way out). Null when the store cannot be read: the caller stops.
     */
    fun noUploadNamesOrNull(context: Context, backupOn: Boolean): Set<String>? {
        val all = runCatching { prefs(context).all }.getOrNull() ?: return null
        val tombstoned = com.baba.callvault.data.recordings.UploadTombstones.liveNamesOrNull(context) ?: return null
        if (!backupOn) return all.keys.toSet() + tombstoned
        // An entry that cannot be read counts as on its way out: nothing is uploaded on a guess.
        val leaving = all.filter { (name, value) -> (value as? String)?.let { parse(name, it) }.let { it == null || it.deleteRequested || it.isBusy() } }.keys
        return leaving + tombstoned
    }

    /**
     * Whether a held call's phone copy must stay now: the name is held and its question is younger than min(the chosen period, 7 days)
     * (H1). Null when the store is unreadable; the caller keeps the copy.
     */
    fun keepsDeviceCopyOrNull(context: Context, displayName: String, now: Long = System.currentTimeMillis()): Boolean? {
        val raw = runCatching { prefs(context).getString(displayName, null) }.getOrElse { return null } ?: return false
        val held = parse(displayName, raw) ?: return true // a held name we cannot read: keep
        return now - minOf(held.askedAt, now) < deviceKeepMs(context)
    }

    /** Held names whose phone copy stays (see [keepsDeviceCopyOrNull]); null when unreadable. */
    fun deviceKeptNamesOrNull(context: Context, now: Long = System.currentTimeMillis()): Set<String>? =
        pendingNamesOrNull(context)?.filterTo(HashSet()) { keepsDeviceCopyOrNull(context, it, now) != false }

    private fun deviceKeepMs(context: Context): Long {
        val prefs = com.baba.callvault.data.AppPreferences(context)
        val eff = AfterCallPolicy.effectiveChoice(prefs.getAfterCallUnanswered(), prefs.getAfterCallUnansweredHours(), prefs.isAfterCallBackupWhileWaiting())
        return minOf(eff.hours.toLong(), AfterCallPolicy.MAX_UNANSWERED_HOURS.toLong()) * MS_PER_HOUR
    }

    private fun update(context: Context, displayName: String, change: (Held) -> Held): Held? = runCatching {
        synchronized(lock) {
            val held = peek(context, displayName) ?: return@synchronized null
            val updated = change(held)
            if (write(context, updated)) updated else null
        }
    }.getOrElse {
        AppLogger.w(TAG, "Could not update a held recording: ${it.message}")
        null
    }

    /** Called under [lock]. Committed before it is used, so a restart can never hand the same id out twice. */
    private fun allocateNotificationId(context: Context): Int {
        val ids = context.getSharedPreferences(IDS_PREFS_NAME, Context.MODE_PRIVATE)
        val last = if (ids.contains(KEY_LAST_ID)) ids.getInt(KEY_LAST_ID, 0) else null
        val inUse = runCatching { prefs(context).all.keys.mapNotNull { peek(context, it)?.notificationId }.toSet() }.getOrDefault(emptySet())
        var next = AfterCallPolicy.nextNotificationId(last)
        var tries = 0
        while (next in inUse && tries++ < MAX_ID_TRIES) next = AfterCallPolicy.nextNotificationId(next)
        if (next in inUse) AppLogger.w(TAG, "Every question id is taken; reusing one")
        commit(ids) { putInt(KEY_LAST_ID, next) }
        return next
    }

    private fun write(context: Context, held: Held): Boolean {
        val value = JSONObject()
            .put(FIELD_URI, held.uri.toString())
            .put(FIELD_MIME, held.mimeType)
            .put(FIELD_ASKED_AT, held.askedAt)
            .put(FIELD_VOIP, held.isVoip)
            .put(FIELD_NOTIFICATION_ID, held.notificationId)
            .put(FIELD_DELETE_REQUESTED, held.deleteRequested)
            .put(FIELD_DISMISSED, held.dismissed)
            .put(FIELD_SHOWN_AT, held.shownAt)
            .put(FIELD_USER_DELETE_STARTED, held.userDeleteStarted)
            .put(FIELD_DRIVE_ROUTED, held.driveRouted)
            .put(FIELD_SHOWN_ELAPSED, held.shownElapsed)
            .put(FIELD_SHOWN_BOOT, held.shownBoot)
            .put(FIELD_SHOWN_HWM, held.shownHwm)
            .apply {
                held.uploadedAudio?.let { put(FIELD_UPLOADED_AUDIO, idJson(it)) }
                held.uploadedSidecar?.let { put(FIELD_UPLOADED_SIDECAR, idJson(it)) }
                if (held.timeoutClaimedAt != 0L) put(FIELD_TIMEOUT_CLAIMED_AT, held.timeoutClaimedAt)
                if (held.deleting) put(FIELD_DELETING, true)
            }
            .toString()
        return commit(prefs(context)) { putString(held.displayName, value) }
    }

    private fun parse(displayName: String, raw: String): Held? = runCatching {
        val json = JSONObject(raw)
        Held(
            displayName = displayName,
            uri = json.getString(FIELD_URI).toUri(),
            mimeType = json.getString(FIELD_MIME),
            askedAt = json.optLong(FIELD_ASKED_AT, 0L),
            isVoip = json.optBoolean(FIELD_VOIP, false),
            notificationId = json.optInt(FIELD_NOTIFICATION_ID, AfterCallPolicy.NOTIFICATION_ID_BASE),
            deleteRequested = json.optBoolean(FIELD_DELETE_REQUESTED, false),
            dismissed = json.optBoolean(FIELD_DISMISSED, false),
            shownAt = json.optLong(FIELD_SHOWN_AT, 0L),
            userDeleteStarted = json.optBoolean(FIELD_USER_DELETE_STARTED, false),
            driveRouted = json.optBoolean(FIELD_DRIVE_ROUTED, false),
            shownElapsed = json.optLong(FIELD_SHOWN_ELAPSED, 0L),
            shownBoot = json.optInt(FIELD_SHOWN_BOOT, -1),
            shownHwm = json.optLong(FIELD_SHOWN_HWM, 0L),
            uploadedAudio = json.optJSONObject(FIELD_UPLOADED_AUDIO)?.let(::idOf),
            uploadedSidecar = json.optJSONObject(FIELD_UPLOADED_SIDECAR)?.let(::idOf),
            timeoutClaimedAt = json.optLong(FIELD_TIMEOUT_CLAIMED_AT, 0L),
            deleting = json.optBoolean(FIELD_DELETING, false),
        )
    }.getOrNull()

    private fun idJson(id: UploadId) = JSONObject().put("uri", id.uri).put("size", id.size).put("mtime", id.mtime)

    /** An upload identity that cannot be read in full is no identity: null keeps the Drive copy. */
    private fun idOf(json: JSONObject): UploadId? {
        val uri = json.optString("uri", "")
        val size = json.optLong("size", -1L)
        val mtime = json.optLong("mtime", -1L)
        return if (uri.isBlank() || size <= 0L || mtime <= 0L) null else UploadId(uri, size, mtime)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun ids(context: Context) = context.getSharedPreferences(IDS_PREFS_NAME, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // Deliberate: see the class KDoc — these must survive process death.
    private inline fun commit(prefs: SharedPreferences, block: SharedPreferences.Editor.() -> Unit): Boolean =
        prefs.edit().apply(block).commit()
}
