/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.TranscriptRekey
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.transcription.TranscriptionInFlight
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import org.json.JSONObject
import java.util.UUID

/**
 * A call a rescan forgot: what the catalog knew of its file, and where its transcript, notes, summary and tags now are.
 *
 * Forgetting a call only drops its catalog row. Its data is never deleted by a rescan, but it must not stay under the
 * old file NAME either: a name can be used again (another recorder's "Recording.m4a", a file the user makes again), and a
 * new file would then show someone else's call. So the data moves, in one transaction, to a [key] no file can be called,
 * and comes back to a file only when [attach] is run for it, which only the user's tap does.
 */
data class Forgotten(
    val key: String,
    val name: String,
    val size: Long?,
    val modifiedMs: Long,
    val fingerprint: String?,
    val forgottenAt: Long,
)

object ForgottenRecordings {

    private const val TAG = "CV:Forgotten"
    private const val FILE = "cv_forgotten_recordings"
    private const val KEY_PREFIX = "forgotten:"

    /** What a tap on Attach did. A refusal says which of the three reasons, so the card can tell the user what to do (N2-065). */
    enum class AttachResult(val isRefused: Boolean) {
        ATTACHED(false),

        /** The file is being transcribed: try again when it has finished. */
        REFUSED_TRANSCRIBING(true),

        /** The earlier recording's data, or the file it was to go to, is no longer there. */
        REFUSED_RECORD_GONE(true),

        /** The file already has a transcript or notes of its own: two calls' text is never merged by a guess. */
        REFUSED_HAS_DATA(true),
    }

    /** The data move. A seam so a test can make it fail. */
    @androidx.annotation.VisibleForTesting
    internal var mover: suspend (Context, String, String) -> Boolean = TranscriptRekey::rename

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun journal(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        DriveCopyJournal.record(context, SafeLine.of(LibraryLines.FORGOTTEN_PREFIXED, Arg.line(line)))
    }

    /**
     * Moves the data of [entry]'s call to a key of its own and remembers what the file was. Null (nothing done) when the
     * call has no data, was parked already, or the move failed. Committed before the move, so a crash leaves a record
     * whose data is still under the name (found again at the next rescan), never data nobody can find.
     */
    suspend fun park(context: Context, entry: RecordingEntry): Forgotten? {
        val name = entry.displayName
        if (!TranscriptRekey.hasData(context, name)) return null
        val key = "$KEY_PREFIX${UUID.randomUUID()}:$name"
        val record = Forgotten(key, name, entry.localSizeBytes, entry.lastModified, entry.fingerprint, System.currentTimeMillis())
        write(context, record)
        if (!mover(context, name, key)) {
            remove(context, key)
            journal(context, SafeLine.of(LibraryLines.FORGOTTEN_DATA_NOT_SET_ASIDE, Arg.recording(name)))
            return null
        }
        journal(context, SafeLine.of(LibraryLines.FORGOTTEN_DATA_SET_ASIDE, Arg.recording(name)))
        return record
    }

    fun all(context: Context): List<Forgotten> = prefs(context).all.mapNotNull { (key, raw) ->
        runCatching {
            val j = JSONObject(raw as String)
            Forgotten(
                key = key,
                name = j.getString("name"),
                size = if (j.isNull("size")) null else j.getLong("size"),
                modifiedMs = j.getLong("modified"),
                fingerprint = if (j.isNull("fingerprint")) null else j.getString("fingerprint"),
                forgottenAt = j.getLong("at"),
            )
        }.onFailure { AppLogger.w(TAG, "Dropped an unreadable forgotten-call record ($key): ${it.message}") }.getOrNull()
    }

    /** Most forgotten calls matched against the catalog in one scan: enough, and bounded. */
    const val MAX_RECORDS_PER_SCAN = 50

    /**
     * Catalogued files that may be a forgotten call's file: same size, no data of their own, and the fingerprint (or size,
     * container and time) of the record. Cheap metadata only, from the catalog, so it works on every rescan and not only
     * for a file that is new in this one. The newest [limit] records are looked at.
     */
    suspend fun offerCandidates(
        context: Context,
        catalog: List<RecordingEntry>,
        limit: Int = MAX_RECORDS_PER_SCAN,
    ): List<ForgottenMatcher.Match> {
        val records = all(context).sortedByDescending { it.forgottenAt }.take(limit)
        if (records.isEmpty()) return emptyList()
        val sizes = records.mapNotNull { FileFingerprint.parse(it.fingerprint)?.size ?: it.size }.toSet()
        // A superseded 2.5.1 original (G02-E2) is never offered another call's data; unknown means no offer this time.
        val shown = SupersededOriginals.withoutOrNull(context, catalog) { it.displayName } ?: return emptyList()
        val candidates = shown.filter {
            it.localUri != null && it.localSizeBytes in sizes && !RecordingCatalog.isSidecarFile(it.displayName) &&
                !TranscriptRekey.hasData(context, it.displayName)
        }
        val byUri = candidates.associateBy { it.localUri!! }
        val files = candidates.map {
            Listed(it.displayName, it.localUri!!, it.localSizeBytes ?: 0L, FileFingerprint.parse(it.fingerprint)?.modifiedMs ?: it.lastModified)
        }
        return ForgottenMatcher.match(records, files) { FileFingerprint.parse(byUri[it.uri]?.fingerprint) }
            .filterNot { isDeclined(context, it) }
    }

    private const val DECLINED_FILE = "cv_forgotten_declined"

    private fun declinedPrefs(context: Context) = context.applicationContext.getSharedPreferences(DECLINED_FILE, Context.MODE_PRIVATE)

    private fun pairKey(key: String, to: String) = "$key|$to"

    /**
     * The offer that is waiting for the file [name], for the app to show on that recording (so it works without notification
     * permission), or null. A pair the user declined is never offered again; ignoring or swiping a notification is not a "no".
     */
    suspend fun pendingFor(context: Context, name: String): ForgottenMatcher.Match? =
        offerCandidates(context, RecordingCatalog.all(context)).firstOrNull { it.to.name == name }

    /** The user's explicit "No": this pair is never offered again, by notification or in the app. Committed. */
    fun decline(context: Context, key: String, to: String) {
        declinedPrefs(context).edit().putLong(pairKey(key, to), System.currentTimeMillis()).commit()
        journal(context, SafeLine.of(LibraryLines.FORGOTTEN_DECLINED))
    }

    private fun isDeclined(context: Context, m: ForgottenMatcher.Match) =
        declinedPrefs(context).contains(pairKey(m.forgotten.key, m.to.name))

    /** One line for the debug report: how many forgotten calls' data is being kept (the user's data, never deleted). */
    fun reportLine(context: Context): String? = reportSafeLine(context)?.render()

    /** [reportLine] as a typed line, for the always-on journal. */
    fun reportSafeLine(context: Context): SafeLine? {
        val records = all(context)
        if (records.isEmpty()) return null
        val oldestDays = (System.currentTimeMillis() - records.minOf { it.forgottenAt }) / DAY_MS
        return SafeLine.of(LibraryLines.FORGOTTEN_KEPT_REPORT, Arg.count(records.size), Arg.count(oldestDays.coerceAtLeast(0).toInt()))
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000

    fun remove(context: Context, key: String) {
        prefs(context).edit().remove(key).commit()
    }

    private fun write(context: Context, r: Forgotten) {
        val json = JSONObject()
            .put("name", r.name).put("size", r.size ?: JSONObject.NULL).put("modified", r.modifiedMs)
            .put("fingerprint", r.fingerprint ?: JSONObject.NULL).put("at", r.forgottenAt)
        prefs(context).edit().putString(r.key, json.toString()).commit()
    }

    /**
     * The user's tap: gives the call's data to the file now called [to]. Re-checks everything at the moment of the tap:
     * the file is catalogued, not being transcribed, and has no data of its own, and the record still has its data.
     */
    suspend fun attach(context: Context, key: String, to: String): AttachResult {
        if (all(context).none { it.key == key }) return refuse(context, LibraryLines.FORGOTTEN_ATTACH_REFUSED_RECORD_GONE, AttachResult.REFUSED_RECORD_GONE)
        if (RecordingCatalog.contains(context, to) != true) return refuse(context, LibraryLines.FORGOTTEN_ATTACH_REFUSED_NOT_CATALOGUED, AttachResult.REFUSED_RECORD_GONE)
        if (TranscriptionInFlight.isAmong(listOf(to))) return refuse(context, LibraryLines.FORGOTTEN_ATTACH_REFUSED_TRANSCRIBING, AttachResult.REFUSED_TRANSCRIBING)
        if (!TranscriptRekey.hasData(context, key)) {
            remove(context, key)
            return refuse(context, LibraryLines.FORGOTTEN_ATTACH_REFUSED_DATA_GONE, AttachResult.REFUSED_RECORD_GONE)
        }
        if (!TranscriptRekey.rename(context, key, to)) {
            return if (TranscriptRekey.hasData(context, to)) refuse(context, LibraryLines.FORGOTTEN_ATTACH_REFUSED_HAS_DATA, AttachResult.REFUSED_HAS_DATA)
            else refuse(context, LibraryLines.FORGOTTEN_ATTACH_REFUSED_NOT_MOVED, AttachResult.REFUSED_RECORD_GONE)
        }
        remove(context, key)
        val shownTo = Arg.recording(to)
        journal(context, SafeLine.of(LibraryLines.FORGOTTEN_ATTACHED, shownTo))
        return AttachResult.ATTACHED
    }

    private fun refuse(context: Context, why: LibraryLines, result: AttachResult): AttachResult {
        journal(context, SafeLine.of(why))
        return result
    }
}

/**
 * Which new file looks like a forgotten call. With a fingerprint, the bytes must match; without one, size, container and
 * modification time within 2 s. A pair is made only when it is unique both ways, and it is only ever a suggestion.
 */
object ForgottenMatcher {

    data class Match(val forgotten: Forgotten, val to: Listed)

    fun match(records: List<Forgotten>, added: List<Listed>, fingerprintOf: (Listed) -> FileFingerprint?): List<Match> {
        val prints = HashMap<String, FileFingerprint?>()
        fun printOf(file: Listed) = prints.getOrPut(file.uri) { fingerprintOf(file) }

        val hits = LinkedHashMap<Forgotten, List<Listed>>()
        for (r in records) {
            val ext = r.name.substringAfterLast('.', "").lowercase()
            val old = FileFingerprint.parse(r.fingerprint)
            val same = added.filter { file ->
                file.name.substringAfterLast('.', "").lowercase() == ext && when {
                    old != null -> file.sizeBytes == old.size && printOf(file)?.let { FileFingerprint.isSameFile(old, it) } == true
                    r.size != null -> file.sizeBytes == r.size &&
                        kotlin.math.abs(file.lastModified - r.modifiedMs) <= FileFingerprint.MTIME_TOLERANCE_MS
                    else -> false
                }
            }
            if (same.isNotEmpty()) hits[r] = same
        }
        val wantedBy = hits.values.filter { it.size == 1 }.groupingBy { it.single() }.eachCount()
        return hits.mapNotNull { (r, files) ->
            files.singleOrNull()?.takeIf { wantedBy[it] == 1 }?.let { Match(r, it) }
        }
    }
}
