/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences

/**
 * The settings that make the app delete or drop recordings on its own (G09-A, design §2.3). A file or an old phone that makes
 * one of them STRICTER than what this phone has is asked about first; everything else is applied as it comes.
 */
object DeletingSettings {

    const val RETENTION_LINKED = "retention_linked"
    const val RETENTION_LOCAL = "retention_local_days"
    const val RETENTION_DRIVE = "retention_drive_days"
    const val STORAGE_CAP = "storage_cap_bytes"
    const val MIN_DURATION = "min_duration_seconds"
    const val AFTER_CALL_MODE = "after_call_mode"
    const val AFTER_CALL_UNANSWERED = "after_call_unanswered"
    /** #539: a shorter trash time (or Off) deletes trashed calls sooner, so an import that shortens it is asked first. */
    const val TRASH_KEEP_DAYS = com.baba.callvault.data.trash.TrashSettings.KEY_KEEP_DAYS
    /** #539: "Always delete permanently" skips the trash, so an import that picks it is asked first. */
    const val DELETE_DEFAULT = com.baba.callvault.data.trash.TrashSettings.KEY_DELETE_DEFAULT

    /** Every key a stricter line can be built from. After-call unanswered is in it: Ask + delete-if-unanswered deletes (r2 M2). */
    val KEYS: Set<String> = setOf(
        RETENTION_LINKED, RETENTION_LOCAL, RETENTION_DRIVE, STORAGE_CAP, MIN_DURATION, AFTER_CALL_MODE, AFTER_CALL_UNANSWERED,
        TRASH_KEEP_DAYS, DELETE_DEFAULT,
    )

    /** What each deleting setting reads as when the phone has nothing stored. */
    fun defaultOf(key: String): Any? = when (key) {
        RETENTION_LINKED -> AppPreferences.DefaultsValue.RETENTION_LINKED
        RETENTION_LOCAL -> AppPreferences.DefaultsValue.RETENTION_LOCAL_DAYS
        RETENTION_DRIVE -> AppPreferences.DefaultsValue.RETENTION_DRIVE_DAYS
        STORAGE_CAP -> AppPreferences.DefaultsValue.STORAGE_CAP_BYTES
        MIN_DURATION -> AppPreferences.DefaultsValue.MIN_DURATION_SECONDS
        AFTER_CALL_MODE -> AppPreferences.DefaultsValue.AFTER_CALL_MODE.key
        AFTER_CALL_UNANSWERED -> AppPreferences.DefaultsValue.AFTER_CALL_UNANSWERED.key
        TRASH_KEEP_DAYS -> com.baba.callvault.data.trash.TrashSettings.DEFAULT_KEEP_DAYS
        DELETE_DEFAULT -> com.baba.callvault.data.trash.DeleteDefault.ASK.key
        else -> null
    }

    /** One line of the dialog: which setting, what it is now and what the file makes it. */
    data class Line(val id: Id, val keys: Set<String>, val from: Any?, val to: Any?)

    enum class Id { KEEP_LOCAL, KEEP_DRIVE, SPACE_LIMIT, MIN_LENGTH, ASK_AND_DELETE, TRASH_KEEP, TRASH_DELETE_DEFAULT }

    /**
     * What [key] holds now. A key never stored reads as its default; a stored value of the wrong type reads as [UNKNOWN]
     * (it counts as stricter, so it is asked).
     */
    fun currentOf(key: String, stored: Map<String, Any?>): Any? {
        if (!stored.containsKey(key)) return defaultOf(key)
        val raw = stored[key]
        val fits = when (key) {
            RETENTION_LINKED -> raw is Boolean
            RETENTION_LOCAL, RETENTION_DRIVE, MIN_DURATION, TRASH_KEEP_DAYS -> raw is Int
            STORAGE_CAP -> raw is Long
            else -> raw is String
        }
        return if (fits) raw else UNKNOWN
    }

    /** Marker for "stored, but not in the type the reader expects". */
    val UNKNOWN = Any()

    private fun longOf(v: Any?): Long? = when (v) { is Int -> v.toLong(); is Long -> v; else -> null }

    /** Stricter for an age or a size: from off or unknown to on, or on to a smaller number. */
    private fun shorter(from: Any?, to: Long): Boolean {
        if (to <= 0L) return false
        val f = longOf(from) ?: return true
        return f <= 0L || to < f
    }

    /** The lines [accepted] adds on top of [stored], in the order the dialog lists them. */
    fun linesFor(accepted: Map<String, Any>, stored: Map<String, Any?>): List<Line> {
        val lines = ArrayList<Line>()
        fun periodLine(id: Id, key: String) {
            val to = accepted[key] as? Int ?: return
            val from = currentOf(key, stored)
            if (shorter(from, to.toLong())) lines += Line(id, setOf(key), from.takeIf { it !== UNKNOWN }, to)
        }
        periodLine(Id.KEEP_LOCAL, RETENTION_LOCAL)
        periodLine(Id.KEEP_DRIVE, RETENTION_DRIVE)
        (accepted[STORAGE_CAP] as? Long)?.let { to ->
            val from = currentOf(STORAGE_CAP, stored)
            if (shorter(from, to)) lines += Line(Id.SPACE_LIMIT, setOf(STORAGE_CAP), from.takeIf { it !== UNKNOWN }, to)
        }
        (accepted[MIN_DURATION] as? Int)?.let { to ->
            val from = currentOf(MIN_DURATION, stored)
            val fromInt = from as? Int
            if (fromInt == null || to > fromInt) lines += Line(Id.MIN_LENGTH, setOf(MIN_DURATION), fromInt, to)
        }
        pairLine(accepted, stored)?.let { lines += it }
        trashKeepLine(accepted, stored)?.let { lines += it }
        deleteDefaultLine(accepted, stored)?.let { lines += it }
        return lines
    }

    /**
     * #539: the trash keeps deletes for less time. Off (0) from any number is stricter (every delete becomes permanent); a number
     * from Off is not (deletes become recoverable); an unreadable current value is asked.
     */
    private fun trashKeepLine(accepted: Map<String, Any>, stored: Map<String, Any?>): Line? {
        val to = accepted[TRASH_KEEP_DAYS] as? Int ?: return null
        val from = currentOf(TRASH_KEEP_DAYS, stored)
        val fromInt = from as? Int
        val stricter = when {
            fromInt == null -> true
            to == fromInt -> false
            to <= 0 -> true
            fromInt <= 0 -> false
            else -> to < fromInt
        }
        return if (stricter) Line(Id.TRASH_KEEP, setOf(TRASH_KEEP_DAYS), fromInt, to) else null
    }

    /** #539: "Always delete permanently" from anything else is stricter; an unreadable current value is asked when the file picks it. */
    private fun deleteDefaultLine(accepted: Map<String, Any>, stored: Map<String, Any?>): Line? {
        val to = accepted[DELETE_DEFAULT] as? String ?: return null
        val permanent = com.baba.callvault.data.trash.DeleteDefault.PERMANENT.key
        if (to != permanent) return null
        val from = currentOf(DELETE_DEFAULT, stored)
        if (from == permanent) return null
        return Line(Id.TRASH_DELETE_DEFAULT, setOf(DELETE_DEFAULT), from.takeIf { it !== UNKNOWN }, to)
    }

    /** True when mode is Ask AND unanswered is delete-after-24h. An unreadable half is not the pair (the fallback keeps more). */
    private fun isPair(mode: Any?, unanswered: Any?): Boolean =
        mode == AppPreferences.AfterCallMode.ASK.key && unanswered == AppPreferences.AfterCallUnanswered.DELETE_AFTER_24H.key

    private fun pairLine(accepted: Map<String, Any>, stored: Map<String, Any?>): Line? {
        if (AFTER_CALL_MODE !in accepted && AFTER_CALL_UNANSWERED !in accepted) return null
        val modeNow = currentOf(AFTER_CALL_MODE, stored)
        val unansweredNow = currentOf(AFTER_CALL_UNANSWERED, stored)
        val modeAfter = accepted[AFTER_CALL_MODE] ?: modeNow
        val unansweredAfter = accepted[AFTER_CALL_UNANSWERED] ?: unansweredNow
        if (isPair(modeNow, unansweredNow) || !isPair(modeAfter, unansweredAfter)) return null
        // Skipping this line must leave the pair false: drop the half the file changes toward deleting.
        val unansweredChanges = AFTER_CALL_UNANSWERED in accepted && accepted[AFTER_CALL_UNANSWERED] != unansweredNow
        val keys = if (unansweredChanges) setOf(AFTER_CALL_UNANSWERED) else setOf(AFTER_CALL_MODE)
        return Line(Id.ASK_AND_DELETE, keys, null, null)
    }

    /** The line the card shows before a deleting value is used: `<setting>: <safe> -> <stored reading>`; null when the key deletes nothing by itself. */
    fun useLine(key: String, reading: Any?): Line? {
        val id = when (key) {
            RETENTION_LOCAL -> Id.KEEP_LOCAL
            RETENTION_DRIVE -> Id.KEEP_DRIVE
            STORAGE_CAP -> Id.SPACE_LIMIT
            MIN_DURATION -> Id.MIN_LENGTH
            TRASH_KEEP_DAYS -> Id.TRASH_KEEP
            else -> return null
        }
        if (reading !is Int && reading !is Long) return null
        return Line(id, setOf(key), StoredSettingsCheck.keepValue(key), reading)
    }
}
