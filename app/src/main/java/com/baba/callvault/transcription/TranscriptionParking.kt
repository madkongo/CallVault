/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.utils.AppLogger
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

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun park(context: Context, parked: Parked) {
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
        // Committed: a parked run that a process kill forgets is a run nobody ever starts. Callers are on a worker or IO thread.
        prefs(context).edit().putString(parked.key, json.toString()).commit()
    }

    /**
     * Removes every record of the same run as [parked]: the same recording and kind (or the queue drain), under whichever
     * key it was written (an older after-call record is under `n:`). The worker's own clear when it starts.
     */
    fun clearRun(context: Context, parked: Parked) {
        val same = all(context).filter { it.displayName == parked.displayName && it.afterCall == parked.afterCall }
        val keys = (same.map { it.key } + parked.key).toSet()
        val edit = prefs(context).edit()
        keys.forEach(edit::remove)
        edit.commit()
    }

    fun all(context: Context): List<Parked> = prefs(context).all.mapNotNull { (key, raw) ->
        runCatching {
            val json = JSONObject(raw as String)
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
    }

    fun clear(context: Context, key: String) {
        prefs(context).edit().remove(key).commit()
    }
}
