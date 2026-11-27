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
 * The cloud runs that were held back because mobile data is not allowed and the network is metered (review R23), kept so
 * turning the switch back on can start them at once (audit #16).
 *
 * Such a run used to return "retry", which waits out WorkManager's back-off: up to five hours, whatever the switch said
 * meanwhile. Now it is parked as a one-time request whose network rule follows the switch AT THAT TIME (Wi-Fi only while it
 * is off), and this remembers what is needed to build the same request again when the switch changes.
 *
 * One entry per run, keyed by its recording; the queue drain has a key of its own. Its own SharedPreferences file, read
 * from a worker or the settings screen alike. Entries are small and removed when the run starts.
 */
internal object TranscriptionParking {

    private const val TAG = "CV:TranscriptionParking"
    private const val FILE = "cv_transcription_parked"
    private const val QUEUE_KEY = "queue"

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
    ) {
        /** One run per recording, whatever its language or engine: asking again for the same call replaces it. */
        val key: String get() = displayName?.let { "n:$it" } ?: QUEUE_KEY
    }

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
        // Committed: a parked run that a process kill forgets is a run nobody ever starts. Callers are on a worker or IO thread.
        prefs(context).edit().putString(parked.key, json.toString()).commit()
    }

    fun all(context: Context): List<Parked> = prefs(context).all.mapNotNull { (key, raw) ->
        runCatching {
            val json = JSONObject(raw as String)
            Parked(
                displayName = json.optString("name").takeIf { !json.isNull("name") && it.isNotEmpty() },
                language = json.optString("language").takeIf { !json.isNull("language") && it.isNotEmpty() },
                userRequested = json.optBoolean("user", false),
                service = json.optString("service").takeIf { !json.isNull("service") && it.isNotEmpty() },
                afterCall = json.optBoolean("afterCall", false),
                // A record parked by an older build has none: absent, which is 0 (r3 R3-2).
                requestSeq = if (json.has("requestSeq") && !json.isNull("requestSeq")) json.getLong("requestSeq") else null,
                requestSeqUnread = json.optBoolean("requestSeqUnread", false),
            )
        }.onFailure { AppLogger.w(TAG, "Dropped an unreadable parked run ($key): ${it.message}") }.getOrNull()
    }

    fun clear(context: Context, key: String) {
        prefs(context).edit().remove(key).commit()
    }
}
