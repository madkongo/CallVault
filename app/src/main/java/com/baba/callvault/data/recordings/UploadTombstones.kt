/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.annotation.SuppressLint
import android.content.Context
import com.baba.callvault.utils.AppLogger
import org.json.JSONObject

/**
 * "This held call was deleted while its upload may still have been running" (BabApps #548, design section 5.4).
 *
 * Written by [RecordingDeleter] before it touches a held call's copies, read by the Drive copy worker right after an upload: when a
 * tombstone exists for the name AND the uploaded source is the one that was deleted (same document and size), the Drive document that
 * was just made is deleted instead of stamped. A different source of the same name is never touched. Lives 24 hours; pruned on read.
 * Its own prefs file, so a downgrade ignores it. Every write is a commit (it must survive the process dying).
 */
object UploadTombstones {

    private const val TAG = "CV:UploadTombstones"
    private const val PREFS = "cv_upload_tombstones"
    private const val LIFETIME_MS = 24L * 60 * 60 * 1000

    /** What a tombstone knows about the deleted device copy: its document key and size. Unknown (blank / 0) never matches anything. */
    data class Source(val docKey: String, val size: Long)

    /** True when the tombstone is stored. False: the caller logs it and goes on (the delete is the user's answer). */
    fun write(context: Context, name: String, source: Source?, now: Long = System.currentTimeMillis()): Boolean = runCatching {
        val json = JSONObject().put("at", now).put("key", source?.docKey.orEmpty()).put("size", source?.size ?: 0L).toString()
        commit(context) { putString(name, json) }
    }.getOrElse {
        AppLogger.w(TAG, "Could not store an upload tombstone: ${it.javaClass.simpleName}")
        false
    }

    /**
     * Whether a live tombstone for [name] matches the uploaded [source]. Null: the store cannot be read, or the entry is damaged. The
     * caller then KEEPS and stamps the copy (visible in the library, deletable), never deletes on a guess.
     */
    fun matchesOrNull(context: Context, name: String, source: Source, now: Long = System.currentTimeMillis()): Boolean? = runCatching {
        val raw = prefs(context).getString(name, null) ?: return@runCatching false
        val json = JSONObject(raw)
        if (now - json.getLong("at") > LIFETIME_MS) return@runCatching false
        val key = json.getString("key")
        key.isNotEmpty() && json.getLong("size") > 0L && key == source.docKey && json.getLong("size") == source.size
    }.getOrNull()

    /** Names with a live tombstone (they take no upload); null when unreadable. Expired ones are removed. */
    fun liveNamesOrNull(context: Context, now: Long = System.currentTimeMillis()): Set<String>? = runCatching {
        val all = prefs(context).all
        val live = HashSet<String>()
        val expired = ArrayList<String>()
        for ((name, value) in all) {
            val at = runCatching { JSONObject(value as String).getLong("at") }.getOrNull()
            if (at == null || now - at <= LIFETIME_MS) live += name else expired += name
        }
        if (expired.isNotEmpty()) commit(context) { expired.forEach { remove(it) } }
        live
    }.getOrNull()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // Deliberate: a tombstone must survive process death.
    private inline fun commit(context: Context, block: android.content.SharedPreferences.Editor.() -> Unit): Boolean =
        prefs(context).edit().apply(block).commit()
}
