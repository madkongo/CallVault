/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.userdata

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One call a merged recording was made from, as written in the merge output's sidecar so un-merge survives a new phone. */
data class MergedFrom(
    val name: String,
    val contentKey: String?,
    val offsetMs: Long,
    val durationMs: Long,
    /** What un-merge needs to cut the part out again: the whole manifest row, so a new phone can rebuild it. */
    val frameStart: Int = 0,
    val frameCount: Int = 0,
    val encoderDelayUs: Long = 0L,
    val encoderPaddingUs: Long = 0L,
    val originalLastModified: Long = 0L,
)

/**
 * What the user marked on a recording, as kept in the `callvault.user` block of its `.json` sidecar (BabApps #431).
 *
 * [rev] bumps on every user change, per recording, and is the ledger's revision ([com.baba.callvault.data.transcripts.db.RecordingUserSyncEntry]).
 */
data class UserBlock(
    val contentKey: String?,
    val starred: Boolean,
    val tags: List<String>,
    val rev: Long,
    val updatedMs: Long,
    val mergedFrom: List<MergedFrom> = emptyList(),
    /** Which install wrote this block ([UserOrigin]); null for a file from before origins or a BCR-made one. Compared, never shown. */
    val origin: String? = null,
    /**
     * G02-E2 (design §5c step 6, r2 L2): this recording is a 2.5.1 original a "(repaired)" copy of this name stands for. A rebuilt
     * catalog recreates the superseded mark from it, so the unplayable original is not shown again, starred, after a reinstall.
     */
    val supersededBy: String? = null,
) {
    /** True when there is nothing in this block worth a file of its own. */
    val isEmpty: Boolean get() = !starred && tags.isEmpty() && mergedFrom.isEmpty() && supersededBy == null
}

/** What reading one `.json` sidecar said about user data. Missing is "no information", never "not starred". */
sealed interface UserRead {
    /** A readable file with no user block (a BCR file from before, or a v1 CallVault block): says nothing. */
    data object NoInfo : UserRead

    data class Present(val block: UserBlock) : UserRead

    /** An IO error, torn JSON, or a user block from a newer schema than this build knows: protects its file, never trusted. */
    data class Unreadable(val why: String) : UserRead
}

/**
 * The `.json` sidecar's user block: reading it and writing it into a file, keeping everything else in that file.
 *
 * A reader ignores unknown keys and never turns a missing block into "unstarred" (see [UserRead.NoInfo]).
 */
object UserBlockFormat {

    /** The `callvault` block's own version; 2 adds the `user` block (1 had only the speaker-turn keys). */
    const val CALLVAULT_BLOCK_VERSION = 2

    /** The `user` block's schema, versioned on its own. */
    const val USER_SCHEMA = 1

    private const val CALLVAULT = "callvault"
    private const val SUPERSEDED_BY = "superseded_by"
    private const val USER = "user"

    /** Top-level keys a BCR details file has and a user-only file never does. */
    private val BCR_KEYS = setOf("timestamp_unix_ms", "timestamp", "calls", "output", "package_name", "direction", "sim_slot")

    /** Reads [text] ([null] = the file could not be read). */
    fun read(text: String?): UserRead {
        if (text == null) return UserRead.Unreadable("io")
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return UserRead.Unreadable("json")
        }
        val callvault = root.optJSONObject(CALLVAULT) ?: return UserRead.NoInfo
        val user = callvault.optJSONObject(USER) ?: return UserRead.NoInfo
        if (user.optInt("schema", 0) > USER_SCHEMA) return UserRead.Unreadable("schema")
        return try {
            UserRead.Present(
                UserBlock(
                    contentKey = if (user.isNull("content_key")) null else user.optString("content_key", "").takeIf { it.isNotEmpty() },
                    starred = user.optBoolean("starred", false),
                    tags = user.optJSONArray("tags")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() } } } ?: emptyList(),
                    rev = user.optLong("rev", 0L),
                    updatedMs = user.optLong("updated_unix_ms", 0L),
                    origin = if (user.isNull("origin")) null else user.optString("origin", "").takeIf { it.isNotEmpty() },
                    supersededBy = if (user.isNull(SUPERSEDED_BY)) null else user.optString(SUPERSEDED_BY, "").takeIf { it.isNotEmpty() },
                    mergedFrom = user.optJSONArray("merged_from")?.let { a ->
                        (0 until a.length()).mapNotNull { i ->
                            val o = a.optJSONObject(i) ?: return@mapNotNull null
                            val name = o.optString("name", "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                            MergedFrom(
                                name, if (o.isNull("content_key")) null else o.optString("content_key", "").takeIf { it.isNotEmpty() }, o.optLong("offset_ms", 0L), o.optLong("duration_ms", 0L),
                                o.optInt("frame_start", 0), o.optInt("frame_count", 0), o.optLong("encoder_delay_us", 0L),
                                o.optLong("encoder_padding_us", 0L), o.optLong("original_last_modified", 0L),
                            )
                        }
                    } ?: emptyList(),
                )
            )
        } catch (e: JSONException) {
            UserRead.Unreadable("json")
        }
    }

    /**
     * [existing] with its user block replaced by [block], every other key kept as it was. A null or unparseable [existing]
     * gives a user-only file. [block] null removes the user block.
     */
    fun write(existing: String?, block: UserBlock?): String {
        val root = existing?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val callvault = root.optJSONObject(CALLVAULT) ?: JSONObject().also { root.put(CALLVAULT, it) }
        callvault.put("version", CALLVAULT_BLOCK_VERSION)
        if (block == null) {
            callvault.remove(USER)
        } else {
            callvault.put(USER, toJson(block))
        }
        return root.toString(4)
    }

    private fun toJson(b: UserBlock): JSONObject = JSONObject().apply {
        put("schema", USER_SCHEMA)
        put("content_key", b.contentKey ?: JSONObject.NULL)
        put("starred", b.starred)
        put("tags", JSONArray(b.tags))
        put("rev", b.rev)
        put("updated_unix_ms", b.updatedMs)
        b.origin?.let { put("origin", it) }
        b.supersededBy?.let { put(SUPERSEDED_BY, it) }
        if (b.mergedFrom.isNotEmpty()) {
            put(
                "merged_from",
                JSONArray(b.mergedFrom.map {
                    JSONObject().put("name", it.name).put("content_key", it.contentKey ?: JSONObject.NULL)
                        .put("offset_ms", it.offsetMs).put("duration_ms", it.durationMs)
                        .put("frame_start", it.frameStart).put("frame_count", it.frameCount)
                        .put("encoder_delay_us", it.encoderDelayUs).put("encoder_padding_us", it.encoderPaddingUs)
                        .put("original_last_modified", it.originalLastModified)
                })
            )
        }
    }

    /**
     * The text of a `.json` sidecar copied to a "(repaired)" copy (G02-E2, design §5c step 5): every key kept, but the original's
     * `superseded_by` and content key dropped, because the copy is other bytes and must never inherit the mark. Text that does not
     * parse is copied as it is.
     */
    fun forCopy(text: String): String {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return text
        val user = root.optJSONObject(CALLVAULT)?.optJSONObject(USER) ?: return text
        user.remove(SUPERSEDED_BY)
        user.put("content_key", JSONObject.NULL)
        return root.toString(4)
    }

    /**
     * [existing] (the original's `.json`, or null when it has none) with `superseded_by` = [repaired] in its user block, every other
     * key and the star and tags kept. Null when the file must not be written: a user block from a newer schema, or torn JSON.
     */
    fun withSupersededBy(existing: String?, repaired: String, nowMs: Long, origin: String?): String? {
        val block = when (val read = if (existing == null) UserRead.NoInfo else read(existing)) {
            is UserRead.Present -> read.block.copy(supersededBy = repaired)
            UserRead.NoInfo -> UserBlock(contentKey = null, starred = false, tags = emptyList(), rev = 0L, updatedMs = nowMs, origin = origin, supersededBy = repaired)
            is UserRead.Unreadable -> return null
        }
        return write(existing, block)
    }

    /**
     * [newJson] (a freshly built BCR details file) with the user block of [existingText] carried over, so the call-end
     * rewrite of the file cannot wipe a star. Nothing is carried from a file with no block or one that cannot be read.
     */
    fun carryUserBlock(newJson: String, existingText: String?): String {
        val present = read(existingText) as? UserRead.Present ?: return newJson
        return write(newJson, present.block)
    }

    /** True when [text] holds none of a BCR details file's keys: a file we made only for the user block. Unreadable is false. */
    fun isUserOnly(text: String?): Boolean {
        val root = text?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return false
        return root.keys().asSequence().none { it in BCR_KEYS } && root.optJSONObject(CALLVAULT) != null
    }
}
