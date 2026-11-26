/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.data.transcripts.CascadeReason
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.calls.PhoneCallMatch
import com.baba.callvault.data.calls.PhoneCallReader
import com.baba.callvault.data.calls.SimLabels
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.FileNameStamp
import com.baba.callvault.utils.VoicemailLabel
import com.baba.callvault.transcription.AudioDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * RecordingsRepository enumerates finished recordings for the in-app Home list.
 *
 * Recordings can live in the device folder ([AppPreferences.getRecordingFolderUri]) and/or the Drive
 * folder ([AppPreferences.getDriveFolderUri]) depending on the user's [com.baba.callvault.data.StorageTarget].
 * This repository merges both folders and dedupes by display name (a file may exist in both for BOTH
 * mode, or only in Drive after a DRIVE-only sync). It is intentionally read-only, best-effort, and
 * never throws — on any failure it simply returns whatever it could enumerate (possibly empty).
 */
object RecordingsRepository {

    /** The length to show when one is already known: the file's own stored length first, then the call log's (review N9). */
    internal fun preferredKnownSeconds(fromCallLog: Long?, stored: Long?): Long? = stored ?: fromCallLog

    private const val TAG = "CV:RecordingsRepo"

    /**
     * Audio container extensions the folder scan recognises by name.
     *
     * The first two are what CallVault writes (Opus → .ogg, AAC → .m4a); the rest are everything
     * [ImportableAudio] will store an import as. Derived from that list rather than repeated here,
     * so a format added to the importer cannot end up importable but invisible: the scan otherwise
     * falls back to the provider's MIME type, and a provider that reports `application/octet-stream`
     * for a perfectly good `.mp3` — several file managers do — would drop it from a re-seed.
     */
    private val AUDIO_EXTENSIONS: Set<String> =
        (setOf("ogg", "m4a") + ImportableAudio.ACCEPTED_EXTENSIONS).mapTo(mutableSetOf()) { ".$it" }

    /**
     * Where a recording physically lives, derived from which configured folder(s) a given display
     * name was found in.
     *
     *  - [LOCAL]: present only in the device folder ([AppPreferences.getRecordingFolderUri]).
     *  - [DRIVE]: present only in the Drive folder ([AppPreferences.getDriveFolderUri]).
     *  - [BOTH]:  present in both folders (e.g. BOTH storage mode, or after a Drive sync).
     */
    enum class RecordingSource { LOCAL, DRIVE, BOTH }

    /**
     * A single recording surfaced to the UI. Parsing of [direction]/[displayDate]/[number] is
     * best-effort from the display name; any unparsed field is null and the UI falls back to the
     * raw [displayName].
     *
     * @param uri          Content URI used for playback (SAF single-document URI).
     * @param displayName  The file's display name (including extension).
     * @param sizeBytes    File size in bytes (0 if unknown).
     * @param lastModified Last-modified epoch millis (0 if unknown).
     * @param direction    Parsed call direction, or null if it could not be derived.
     * @param displayDate  A human-friendly date string parsed from the name, or null.
     * @param number       The phone number parsed from the name, or null.
     * @param source       Which folder(s) this recording was found in (LOCAL / DRIVE / BOTH).
     * @param contactName  The contact display name resolved from [number] via PhoneLookup, or null
     *                     when READ_CONTACTS is not granted, no number was parsed, or no match.
     * @param localUri     The device-folder copy's content URI, or null if this name is Drive-only.
     * @param driveUri     The Drive-folder copy's content URI, or null if this name is device-only.
     *                     For a BOTH item both [localUri] and [driveUri] are set, so each physical
     *                     copy can be played individually.
     * @param localSizeBytes Size of the device copy in bytes, or null when there is no device copy.
     * @param driveSizeBytes Size of the Drive copy in bytes, or null when there is no Drive copy.
     */
    data class RecordingItem(
        val uri: Uri,
        val displayName: String,
        val sizeBytes: Long,
        val lastModified: Long,
        val direction: RecordingDirection?,
        val displayDate: String?,
        /** Call start in epoch millis, parsed from the same filename timestamp as [displayDate]. */
        val startedAtMillis: Long?,
        /**
         * How long the call lasted: from the system call log where it is there, otherwise read
         * from the recording's own container. Null only when neither knows — a Drive-only copy,
         * or a file declaring no duration.
         */
        val durationSeconds: Long? = null,
        val number: String?,
        val source: RecordingSource = RecordingSource.LOCAL,
        val contactName: String? = null,
        /** Non-null only for VoIP recordings: the app the call was made in, for a badge/icon. */
        val voipApp: String? = null,
        /** Which SIM a phone call used ("Work", "SIM 2"), when the opt-in SIM label is on; else null. */
        val simLabel: String? = null,
        /**
         * True for a file the user imported rather than a call CallVault recorded.
         *
         * Carried on the item rather than re-derived from the name wherever it is needed, so the
         * marker is read by [ImportedRecording.isImported] — the one place that knows the rule — and
         * every row, badge and sweep is answering the same question the same way.
         */
        val isImported: Boolean = false,
        val localUri: Uri? = null,
        val driveUri: Uri? = null,
        val localSizeBytes: Long? = null,
        val driveSizeBytes: Long? = null
    )

    /** Friendly day format used for the Date facet keys (e.g. "Jun 11, 2026"). */
    private val DAY_KEY_FORMAT = SimpleDateFormat("MMM d, yyyy", Locale.US)

    /**
     * Derives a stable day key for a recording, used by the Home "Date" filter facet. Prefers the
     * date encoded in [RecordingItem.displayDate] (whose shape is "yyyy-MM-dd HH:mm"); when that is
     * absent or unparsable, falls back to formatting [RecordingItem.lastModified]. The same key is
     * used both to build the option list and to match the active filter, so they always agree.
     */
    fun dayKey(item: RecordingItem): String {
        // displayDate is "yyyy-MM-dd HH:mm" — turn the date part into the friendly day label.
        val raw = item.displayDate?.substringBefore(' ')?.takeIf { it.length == 10 }
        if (raw != null) {
            runCatching {
                val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(raw)
                if (parsed != null) return DAY_KEY_FORMAT.format(parsed)
            }
        }
        return DAY_KEY_FORMAT.format(Date(item.lastModified))
    }

    /**
     * Lists all recordings, newest-first, from CallVault's own catalog ([RecordingCatalog]) — NOT a
     * live folder listing. The catalog is the source of truth (written at record-finish and updated by
     * the copy/sweep workers), so the Home list is instant, offline, and immune to a cloud provider's
     * eventually-consistent folder cache: no Google Drive "phantom" recordings and no Drive sync-error
     * toast, because we never enumerate or open the Drive folder here. On first run the catalog is
     * seeded once from a folder scan ([scanFolders]) so recordings made before it existed still appear.
     * Runs on [Dispatchers.IO]; returns an empty list on any error.
     *
     * @param context App context used to access the catalog and resolve contact names.
     * @return The sorted list of recordings (possibly empty); never throws.
     */
    suspend fun listRecordings(context: Context): List<RecordingItem> = withContext(Dispatchers.IO) {
        runCatching {
            // One-time seed for pre-catalog recordings; no-op once any row exists.
            RecordingCatalog.importIfEmpty(context) { scanFolders(context) }
            // Sidecar rows that Drive sync created in earlier versions (BabApps item 6).
            RecordingCatalog.removeStaleSidecarRows(context)

            val items = RecordingCatalog.all(context).mapNotNull { toItem(it) }

            // Resolve contact names from the parsed numbers (PhoneLookup only when READ_CONTACTS is
            // granted), caching by number within this call to avoid duplicate queries. Voicemail is
            // not a real contact, so it gets its label as a fallback after the lookup misses.
            // "No name" is cached as "" — getOrPut re-runs the lambda for stored nulls.
            val hasContactsPermission = PermissionChecks.hasContactsPermission(context)
            val nameCache = HashMap<String, String>()
            // Across passes too (R46): a contact change drops the process-level answers, so a resume only
            // asks the provider about numbers it has not seen since the address book last changed. Only when
            // changes can be watched; otherwise every pass looks up as before.
            val watchingContacts = hasContactsPermission && ContactsChanges.ensureRegistered(context)
            val contactsVersion = ContactsChanges.version.value

            // How long each call lasted, from the system call log — one query for the whole list. It
            // cannot account for every recording: an **app call is never in the call log at all**, and
            // neither is one older than the log keeps.
            val callLog = CallDurationLookup.matchesFor(context, items.mapNotNull { it.startedAtMillis })
            // A merged recording keeps the timestamp of the call it began with, so the system call
            // log answers for that ONE call — 5 minutes for a conversation that is now twenty-five.
            // The log cannot know about merging, so for these the stored length is the only truth.
            val mergedNames = runCatching {
                RecordingDatabase.get(context).mergePartDao().allMergedNames().toSet()
            }.getOrDefault(emptySet())

            var probes = 0
            val startedAtNs = System.nanoTime()

            items.map { item ->
                val logged = item.startedAtMillis?.let { callLog[it] }
                val fromCallLog = if (item.displayName in mergedNames) null else logged?.durationSeconds
                // Fall back to the recording's own container duration. It is not a guess: it is the
                // length of the audio actually captured, which is the more direct answer for a list of
                // recordings. Without it every WhatsApp row showed a blank where its length should be,
                // and the transcription length limit had nothing to judge an app call by.
                //
                // Read ONCE and remembered in the catalog. The original version called this on every
                // list load for every recording the call log could not answer for — every app call
                // (they are never in the call log at all), everything older than the log keeps, and
                // ALL of them when READ_CALL_LOG is not granted, since the lookup then returns an
                // empty map. Each one is a SAF file-descriptor open plus a MediaExtractor, so the cost
                // was O(library) on every ON_RESUME and grew for as long as someone kept using the
                // app. It was reported from the field as the list taking longer and longer to appear,
                // and as a just-finished call seeming not to have recorded — the list is emitted in
                // one piece, so nothing showed until the slowest file had been opened.
                //
                // Precedence is unchanged for an ordinary recording: the call log still wins where it
                // has an answer. A merged one is the exception, and has to be — see above.
                //
                // Only for a device copy: the Drive one would be a network read per row.
                val known = preferredKnownSeconds(fromCallLog, item.durationSeconds)
                val seconds = when {
                    // The recording's own stored length (a rescue, an import, a merge, an earlier probe) wins: the call
                    // log knows only the call it logged, not a file that holds more or less (review N9).
                    known != null -> known
                    // A file whose length could not be read is not opened again on every pass (R46): it is
                    // marked by size and modified time and tried again when either changes or after a wait.
                    item.localUri != null && failedProbes.shouldSkip(
                        item.displayName, item.sizeBytes, item.lastModified, android.os.SystemClock.elapsedRealtime()
                    ) -> null
                    else -> item.localUri?.let { uri ->
                        probes++
                        val probeStartedAt = android.os.SystemClock.elapsedRealtime()
                        val probedMs = AudioDecoder.durationMs(context, uri)
                        // Logging only: a probe over two seconds is what stalls the one-piece list emit.
                        CallEndLog.slowRowProbe(
                            item.displayName, item.sizeBytes, android.os.SystemClock.elapsedRealtime() - probeStartedAt, probedMs
                        )?.let { CallEndLog.record(context, it) }
                        val read = probedMs.takeIf { it > 0 }?.let { (it + 500) / 1000 }
                        // A failed read stays uncached, so a transient failure cannot become a
                        // permanent wrong answer.
                        if (read != null) {
                            failedProbes.clear(item.displayName)
                            RecordingCatalog.setDuration(context, item.displayName, read)
                        } else if (failedProbes.markFailed(
                                item.displayName, item.sizeBytes, item.lastModified, android.os.SystemClock.elapsedRealtime()
                            )
                        ) {
                            // Once per file (and per retry), in the always-on log: why a row has no length.
                            CallEndLog.record(
                                context,
                                "Duration unreadable for ${item.displayName} (${item.sizeBytes} bytes); not retried until it changes or in ${FAILED_PROBE_RETRY_MIN} min"
                            )
                        }
                        read
                    }
                }
                val withDuration = (seconds?.let { item.copy(durationSeconds = it) } ?: item).let { row ->
                    // A file name with no in/out marker (five presets) cannot say which way the call went;
                    // the call log can. Never for an app call or an import — neither is in the call log,
                    // and a carrier call that happened at the same minute must not lend them an arrow.
                    if (row.direction != null || logged == null || !isCarrierCallWithoutDirection(row.displayName)) row
                    else row.copy(direction = if (logged.isIncoming) RecordingDirection.INCOMING else RecordingDirection.OUTGOING)
                }
                // What to resolve a current contact name from. Normally the parsed number. But a
                // contact-only file-name template carries no number, and when no contact was resolved
                // at record time the formatter baked the NUMBER into the contact slot — so fall back to
                // that slot when it still looks like a number. This is what lets a contact saved (or
                // the template changed) after the call show the name without re-recording: the list is
                // re-resolved live each pass, while the file on disk keeps its name. See a tester's report (b).
                val lookupKey = withDuration.number?.takeUnless { it.isBlank() }
                    ?: withDuration.contactName?.takeIf { looksLikePhoneNumber(it) }
                if (lookupKey == null) withDuration
                else {
                    val name = nameCache.getOrPut(lookupKey) {
                        (if (!hasContactsPermission) null
                        else if (watchingContacts) cachedContactName(context, lookupKey, contactsVersion)
                        else lookupContactName(context, lookupKey))
                            ?: VoicemailLabel.labelOrNull(context, lookupKey)
                            ?: ""
                    }
                    if (name.isEmpty()) withDuration else withDuration.copy(contactName = name)
                }
            }.let { rows -> withSimLabels(context, rows) }.also {
                // One line, always, so a "the list is slow" report can be answered with a number
                // instead of a guess. After the first pass `probes` is 0 and this is the cheap path.
                val ms = (System.nanoTime() - startedAtNs) / 1_000_000
                AppLogger.i(TAG, "Listed ${it.size} recordings in ${ms}ms ($probes duration probe(s))")
            }
        }.getOrElse { e ->
            AppLogger.w(TAG, "Failed to list recordings: ${e.message}")
            emptyList()
        }
    }

    /**
     * Maps a catalog [RecordingEntry] to the UI [RecordingItem], deriving direction/date/number from
     * the display name (the filename template encodes them). [RecordingSource] follows which copies are
     * present; the primary playback uri prefers the local copy. Returns null for an empty row (no copy).
     */
    private fun toItem(entry: RecordingEntry): RecordingItem? {
        val localUri = entry.localUri?.toUri()
        val driveUri = entry.driveUri?.toUri()
        val primary = localUri ?: driveUri ?: return null
        val source = when {
            localUri != null && driveUri != null -> RecordingSource.BOTH
            driveUri != null -> RecordingSource.DRIVE
            else -> RecordingSource.LOCAL
        }
        val parsed = parseName(entry.displayName)
        return RecordingItem(
            uri = primary,
            displayName = entry.displayName,
            sizeBytes = entry.localSizeBytes ?: entry.driveSizeBytes ?: 0L,
            lastModified = entry.lastModified,
            direction = parsed.direction,
            displayDate = parsed.displayDate,
            startedAtMillis = parsed.startedAtMillis,
            number = parsed.number,
            contactName = parsed.contactName,
            voipApp = parsed.voipApp,
            isImported = parsed.isImported,
            source = source,
            durationSeconds = entry.durationSeconds,
            localUri = localUri,
            driveUri = driveUri,
            localSizeBytes = entry.localSizeBytes,
            driveSizeBytes = entry.driveSizeBytes
        )
    }

    /**
     * Enumerates the configured SAF folders into catalog rows for the one-time [RecordingCatalog]
     * seed. The device folder is CallVault's source of truth for LOCAL and BOTH (it always keeps the
     * local copy), so in BOTH mode a Drive copy only ANNOTATES a name that also exists locally; a
     * Drive-ONLY name in BOTH mode is a deleted/orphaned file (e.g. a stale Google Drive listing-cache
     * "phantom") and is intentionally NOT seeded. In DRIVE mode the local copy is removed after sync,
     * so Drive is the source of truth and is enumerated directly. No Drive document is ever opened.
     */
    private fun scanFolders(context: Context): List<RecordingEntry> {
        val prefs = AppPreferences(context)
        val target = prefs.getStorageTarget()
        val deviceFolder = prefs.getRecordingFolderUri()
        val driveFolder = prefs.getDriveFolderUri()
        val byName = LinkedHashMap<String, RecordingEntry>()

        // The device folder is walked for EVERY storage target now; what is taken from it is what
        // depends on the target. See [seedsFromDevice].
        if (deviceFolder != null) {
            for (item in enumerateFolder(context, deviceFolder)) {
                if (!seedsFromDevice(target, item.displayName)) continue
                byName.putIfAbsent(
                    item.displayName,
                    RecordingEntry(
                        displayName = item.displayName,
                        localUri = item.uri.toString(),
                        localSizeBytes = item.sizeBytes.takeIf { it > 0L },
                        lastModified = item.lastModified
                    )
                )
            }
        }
        if (target == StorageTarget.DRIVE && driveFolder != null) {
            for (item in enumerateFolder(context, driveFolder)) {
                byName.putIfAbsent(
                    item.displayName,
                    RecordingEntry(
                        displayName = item.displayName,
                        driveUri = item.uri.toString(),
                        driveSizeBytes = item.sizeBytes.takeIf { it > 0L },
                        lastModified = item.lastModified
                    )
                )
            }
        }
        if (target == StorageTarget.BOTH && driveFolder != null) {
            for (item in enumerateFolder(context, driveFolder)) {
                val existing = byName[item.displayName] ?: continue
                byName[item.displayName] = existing.copy(
                    driveUri = item.uri.toString(),
                    driveSizeBytes = item.sizeBytes.takeIf { it > 0L }
                )
            }
        }
        return byName.values.toList()
    }

    /**
     * Whether a file found in the DEVICE folder belongs in a catalog re-seed.
     *
     * For LOCAL and BOTH the device folder is the source of truth and everything in it counts. For
     * DRIVE the local copy is deleted after each sync, so a leftover call there is a copy the sync
     * deliberately removed and must not be raised from the dead.
     *
     * **An import is the exception, and it is why this function exists.** An import is never sent to
     * Drive (`CloudCopyPolicy` refuses it by design), so in DRIVE mode it lives on the device and
     * nowhere else. Enumerating the Drive folder alone — which is what happened until now — would
     * drop every import out of the list on a re-seed while the files themselves sat safely in the
     * folder, leaving the user to take our word that their audio still existed.
     */
    internal fun seedsFromDevice(target: StorageTarget, displayName: String): Boolean =
        target != StorageTarget.DRIVE || ImportedRecording.isImported(displayName)

    /**
     * Deletes the recording represented by [item] everywhere the app surfaces it: the [item]'s own
     * single-document URI, plus any same-named child in the device folder
     * ([AppPreferences.getRecordingFolderUri]) and the Drive folder ([AppPreferences.getDriveFolderUri]).
     * Best-effort and never throws.
     *
     * @return true if at least one underlying file was deleted.
     */
    suspend fun deleteRecording(context: Context, item: RecordingItem): Boolean = withContext(Dispatchers.IO) {
        var deletedAny = false

        // 1. Delete the exact file this row points at.
        var localRefused = false
        val rowCopy = if (item.uri == item.driveUri) DeleteLog.DRIVE else DeleteLog.LOCAL
        val rowOutcome = deleteOne(context, item.uri, rowCopy)
        if (rowOutcome == DeleteLog.Outcome.DELETED) deletedAny = true

        // 2. Delete any same-named copy in the configured folders: the audio copy, the transcript/notes sidecar AND
        // the .json details file beside it, so neither the text nor the details outlive the recording they belong to
        // (the .json used to be missed here, orphaning it on delete, issue #49).
        val prefs = AppPreferences(context)
        val names = RecordingSidecars.namesToDelete(listOf(item.displayName))
        for ((folderUri, copy) in folderCopies(prefs)) {
            if (deleteNamedIn(context, folderUri, names, copy, onRefused = { if (copy == DeleteLog.LOCAL) localRefused = true })) deletedAny = true
        }
        // Warn only if it is really still there: the row's own delete may have been refused and the name pass then got it.
        val rowStillThere = rowCopy == DeleteLog.LOCAL && rowOutcome != DeleteLog.Outcome.DELETED && runCatching {
            DocumentFile.fromSingleUri(context, item.uri)?.exists() == true
        }.getOrDefault(false)
        if (localRefused || rowStillThere) {
            AppLogger.w(TAG, "Local copy of '${item.displayName}' survives: the provider refused the delete, so the recording is still on the device")
        }

        // Drop the recording from the catalog (all copies are gone) so Home reflects the deletion. Not cancellable: the
        // files above are already gone, and a screen closed meanwhile must not leave the row, transcript and notes of
        // a recording that no longer exists (C111).
        withContext(NonCancellable) { RecordingCatalog.removeName(context, item.displayName, CascadeReason.USER_DELETE) }
        deletedAny
    }

    /**
     * Deletes a whole set of recordings as thoroughly as [deleteRecording] does one — every copy in
     * every configured folder, matched by **name**, plus each file's sidecar — but walking each folder
     * **once** for the whole set rather than once per recording.
     *
     * This is what a bulk "delete (both copies)" runs, and it exists because the per-URI
     * [deleteFile] used by a narrowed Device/Drive bulk delete is not thorough enough for the general
     * case: a recording whose stored URI no longer resolves (a stale or MediaStore-style URI) has its
     * `fromSingleUri(...).delete()` quietly return false and survives — exactly the "one row that will
     * not delete" after a Select-all. The name walk is what [deleteRecording] already leans on, and the
     * reason a single-row delete gets that same row where the bulk path missed it.
     */
    suspend fun deleteRecordings(context: Context, items: List<RecordingItem>): Unit =
        withContext(Dispatchers.IO) {
            if (items.isEmpty()) return@withContext

            // The exact file each row points at — the fast path, and the only one that reaches a copy
            // sitting outside the configured folders.
            for (item in items) {
                deleteOne(context, item.uri, if (item.uri == item.driveUri) DeleteLog.DRIVE else DeleteLog.LOCAL)
            }

            // One pass over each folder for the WHOLE set, deleting any audio copy whose name is one
            // of the selected recordings and the transcript/notes sidecar beside it — so the text does
            // not outlive the recording. One listing per folder, not one per recording.
            // The audio, the .md and the .json of each (C41: the .json holds the number and contact name).
            val names = RecordingSidecars.namesToDelete(items.map { it.displayName })
            val prefs = AppPreferences(context)
            for ((folderUri, copy) in folderCopies(prefs)) {
                deleteNamedIn(context, folderUri, names, copy)
            }

            // Drop every one from the catalog by name, so Home reflects the deletion even for a row
            // whose URI delete no-op'd above. Not cancellable, as in [deleteRecording] (C111).
            withContext(NonCancellable) {
                for (item in items) RecordingCatalog.removeName(context, item.displayName, CascadeReason.USER_DELETE)
            }
        }

    /**
     * Deletes every FILE in [folderUri] whose name is in [names], and says whether any went (R44).
     *
     * The folder is read in ONE provider query ([SafHelper.listChildren]) and each match is deleted by its own document,
     * where `DocumentFile.listFiles()` plus a name and a type read per child cost several queries per file. A match is
     * still checked to be a file before it is deleted. If the one-query listing is not available the old walk runs, so a
     * provider that cannot be listed this way deletes exactly as before. Logs the reason for any failure; never throws.
     */
    private fun deleteNamedIn(
        context: Context,
        folderUri: Uri,
        names: Set<String>,
        copy: String,
        onRefused: () -> Unit = {},
    ): Boolean {
        var deletedAny = false
        val listing = runCatching { SafHelper.listChildren(context, folderUri) }.getOrNull()
        if (listing != null) {
            listing.names.forEachIndexed { i, name ->
                if (name !in names) return@forEachIndexed
                runCatching {
                    val doc = DocumentFile.fromSingleUri(context, listing.uris[i])
                    if (doc != null && doc.isFile) {
                        if (doc.delete()) {
                            deletedAny = true
                            DeleteLog.log(TAG, copy, name, DeleteLog.Outcome.DELETED)
                        } else {
                            onRefused()
                            DeleteLog.log(TAG, copy, name, DeleteLog.Outcome.REFUSED)
                        }
                    }
                }.onFailure { e ->
                    onRefused()
                    DeleteLog.log(TAG, copy, name, DeleteLog.Outcome.THREW, e.message)
                }
            }
            return deletedAny
        }
        AppLogger.i(TAG, "Folder $folderUri not listed in one query; walking it the slow way to delete ${names.size} name(s)")
        runCatching {
            val tree = DocumentFile.fromTreeUri(context, folderUri) ?: return@runCatching
            for (doc in tree.listFiles()) {
                if (!doc.isFile || doc.name !in names) continue
                if (doc.delete()) {
                    deletedAny = true
                    DeleteLog.log(TAG, copy, doc.name, DeleteLog.Outcome.DELETED)
                } else {
                    onRefused()
                    DeleteLog.log(TAG, copy, doc.name, DeleteLog.Outcome.REFUSED)
                }
            }
        }.onFailure { e -> AppLogger.w(TAG, "Failed to delete copies in $folderUri: ${e.message}") }
        return deletedAny
    }

    /**
     * Deletes ONLY the single file at [uri] (one physical copy), via
     * [DocumentFile.fromSingleUri]. Unlike [deleteRecording], this does NOT touch same-named copies
     * in the other folder — it is used to delete just the Device or just the Drive copy of a BOTH
     * recording. Best-effort and never throws.
     *
     * @return true if the file was deleted, false otherwise (missing, no permission, or error).
     */
    suspend fun deleteFile(context: Context, uri: Uri): Boolean {
        val orphans = mutableListOf<String>()
        val deleted = deleteCopyFor(context, uri, orphans, CascadeReason.USER_DELETE)
        // The sidecars follow the last copy, so neither the number nor the transcript text outlives the call (C41).
        withContext(NonCancellable) { RecordingSidecars.deleteOrphanedFor(context, orphans) }
        return deleted
    }

    /**
     * [deleteFile] without the sidecar cleanup: the recordings whose last copy this took are added to [orphanedNames]
     * for the caller to pass to [RecordingSidecars.deleteOrphanedFor] once for the whole batch. The retention sweep uses
     * it, so deleting thousands of copies lists each folder once instead of once per copy.
     */
    suspend fun deleteCopy(context: Context, uri: Uri, orphanedNames: MutableCollection<String>): Boolean =
        deleteCopyFor(context, uri, orphanedNames, CascadeReason.RETENTION_DELETE)

    /** [deleteCopy] for a stated [reason]: the clean-up's is [CascadeReason.RETENTION_DELETE], a user's tap is USER_DELETE. */
    private suspend fun deleteCopyFor(
        context: Context, uri: Uri, orphanedNames: MutableCollection<String>, reason: CascadeReason,
    ): Boolean = withContext(Dispatchers.IO) {
        val deleted = deleteOne(context, uri, copyOf(context, uri)) == DeleteLog.Outcome.DELETED
        // Clear this copy from the catalog ONLY if the file is actually gone (dropping the row if it was
        // the last copy). Clearing it regardless is what stranded 123 recordings on one device's Drive:
        // the Drive delete failed, the row was dropped anyway, and since the retention sweep only walks
        // the catalog, the file became both invisible in the app and permanently un-retryable — while
        // the sweep's own docs promised a retry "on the next daily run". Keeping the row is what makes
        // that promise true.
        if (deleted) {
            // Not cancellable: the file is already gone, so the row must follow (C111).
            withContext(NonCancellable) { RecordingCatalog.removeCopyByUri(context, uri, reason) }?.let { orphanedNames += it }
        } else {
            AppLogger.w(TAG, "Keeping the catalog entry for $uri so the next sweep can retry the delete")
        }
        deleted
    }

    /** The folders a recording can sit in, each tagged with which copy it holds. */
    private fun folderCopies(prefs: AppPreferences): List<Pair<Uri, String>> =
        listOfNotNull(
            prefs.getRecordingFolderUri()?.let { it to DeleteLog.LOCAL },
            prefs.getDriveFolderUri()?.let { it to DeleteLog.DRIVE },
        )

    /** Which copy [uri] is, by the folder it is under; "local" when it cannot be told. */
    private fun copyOf(context: Context, uri: Uri): String {
        val drive = AppPreferences(context).getDriveFolderUri()?.toString() ?: return DeleteLog.LOCAL
        return if (uri.toString().startsWith(drive.substringBefore("/document/"))) DeleteLog.DRIVE else DeleteLog.LOCAL
    }

    /** Deletes the single document at [uri] and logs the outcome (deleted, refused or threw); never throws. */
    private fun deleteOne(context: Context, uri: Uri, copy: String): DeleteLog.Outcome {
        var name: String? = null
        return try {
            val doc = DocumentFile.fromSingleUri(context, uri)
            name = doc?.name
            when {
                doc == null || !doc.exists() -> DeleteLog.Outcome.ABSENT
                doc.delete() -> DeleteLog.Outcome.DELETED
                else -> DeleteLog.Outcome.REFUSED
            }.also { DeleteLog.log(TAG, copy, name, it) }
        } catch (e: Throwable) {
            DeleteLog.log(TAG, copy, name, DeleteLog.Outcome.THREW, e.message)
            DeleteLog.Outcome.THREW
        }
    }

    /**
     * One recording's label for a notification: the file name plus at most one contact lookup (shared with the
     * transcription prompt), no folder listing (review F5). A failure is logged and the file's own label is used.
     */
    fun labelFor(context: Context, displayName: String): String {
        val contact = runCatching { com.baba.callvault.transcription.ContactNameResolver.nameFor(context, displayName) }
            .onFailure { AppLogger.w(TAG, "Could not resolve a contact name for a notification: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
        return com.baba.callvault.ui.common.RecordingLabel.fromParts(displayName, contact, parseName(displayName).number)
    }

    /**
     * Resolves [phoneNumber] to a contact display name via [ContactsContract.PhoneLookup].
     * Mirrors the lookup in [com.baba.callvault.utils.RecordingFileNameFormatter] (whose equivalent
     * helper is private and not reusable from here). Caller must verify READ_CONTACTS first.
     * Never throws; returns null when there is no match.
     */
    private fun lookupContactName(context: Context, phoneNumber: String): String? =
        runCatching { lookupContactNameOrThrow(context, phoneNumber) }.getOrNull()

    /** [lookupContactName] across list passes: see [ContactsChanges]. A lookup that throws is logged and not remembered. */
    private fun cachedContactName(context: Context, phoneNumber: String, contactsVersion: Long): String? =
        runCatching {
            contactNames.resolve(phoneNumber, contactsVersion) { lookupContactNameOrThrow(context, phoneNumber) }
        }.onFailure { e ->
            AppLogger.w(TAG, "Contact lookup failed, not remembered: ${e.message}")
        }.getOrNull()?.takeIf { it.isNotEmpty() }

    private val contactNames = ContactNameCache()
    private val failedProbes = FailedProbeMarks()
    private const val FAILED_PROBE_RETRY_MIN = 30

    private fun lookupContactNameOrThrow(context: Context, phoneNumber: String): String? = run {
        val lookupUri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber)
        )
        val projection = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)
        context.contentResolver.query(lookupUri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                if (nameIndex != -1) cursor.getString(nameIndex) else null
            } else null
        }
    }

    /**
     * Enumerates one SAF folder, filtering to audio files. Never throws.
     *
     * Phantom defense lives in [listRecordings], not here: in BOTH mode a Drive-only name (the shape a
     * stale Google Drive listing-cache "phantom" takes) is never surfaced because the device folder is
     * authoritative. We deliberately do NOT open Drive documents to probe them — that makes the Google
     * Drive app raise its own "synchronization issue" toast. The cheap metadata check below still drops
     * obviously-dead/zero-byte entries.
     */
    /**
     * [enumerateFolder], but null when the folder could not be listed, where [enumerateFolder] answers an empty list
     * (and DocumentFile.listFiles turns a failed query into "no files"). For callers that must tell "failed" from
     * "empty", such as the retention sweep's "kept for Drive" count (review N3). The other callers keep the old
     * answer. Logs the reason; never throws.
     */
    internal fun enumerateFolderOrNull(context: Context, folderUri: Uri): List<RecordingItem>? {
        val listable = runCatching {
            val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                folderUri, android.provider.DocumentsContract.getTreeDocumentId(folderUri),
            )
            context.contentResolver.query(
                children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null,
            )?.use { true } ?: false
        }.getOrElse { e ->
            AppLogger.w(TAG, "Folder $folderUri could not be queried: ${e.message}")
            false
        }
        if (!listable) {
            AppLogger.w(TAG, "Folder $folderUri could not be listed; reporting it as unknown, not empty")
            return null
        }
        return runCatching {
            val tree = DocumentFile.fromTreeUri(context, folderUri) ?: error("no document for the tree")
            tree.listFiles().filter { it.isFile && isAudio(it) && isUsable(it) }.map { toItem(it) }
        }.getOrElse { e ->
            AppLogger.w(TAG, "Failed to enumerate folder $folderUri: ${e.message}")
            null
        }
    }

    internal fun enumerateFolder(context: Context, folderUri: Uri): List<RecordingItem> {
        val result = mutableListOf<RecordingItem>()
        runCatching {
            val tree = DocumentFile.fromTreeUri(context, folderUri)
            val files = tree?.listFiles() ?: emptyArray()
            for (doc in files) {
                if (doc.isFile && isAudio(doc) && isUsable(doc)) {
                    result.add(toItem(doc))
                }
            }
        }.onFailure { e ->
            AppLogger.w(TAG, "Failed to enumerate folder $folderUri: ${e.message}")
        }
        return result
    }

    /**
     * True if [doc] still exists and is non-empty per its metadata — drops obviously-dead and
     * zero-byte entries. Best-effort: treats a thrown query as not-usable. (Stale cloud-cache phantoms,
     * whose metadata can still look valid, are handled structurally in [listRecordings].)
     */
    private fun isUsable(doc: DocumentFile): Boolean = runCatching {
        doc.exists() && doc.canRead() && doc.length() > 0L
    }.getOrDefault(false)

    /** True if the document looks like a CallVault audio file (by extension or an audio mime type). */
    private fun isAudio(doc: DocumentFile): Boolean {
        if (isAudioName(doc.name)) return true
        return doc.type?.startsWith("audio/") == true
    }

    /**
     * Whether [displayName] alone is enough to call a file audio.
     *
     * Split out from [isAudio] so the extension half can be proved without a [DocumentFile]. It is
     * the half that matters: the MIME fallback below it depends on a provider reporting a useful
     * type, and several file managers report `application/octet-stream` for a perfectly good `.mp3`.
     */
    internal fun isAudioName(displayName: String?): Boolean {
        val name = displayName?.lowercase().orEmpty()
        return AUDIO_EXTENSIONS.any { name.endsWith(it) }
    }

    /** A number needs at least this many digits to be taken for a phone number rather than a name. */
    private const val MIN_NUMBER_DIGITS = 5

    /** Non-digit characters a phone number is allowed to carry. Anything else means it is a name. */
    private const val PHONE_PUNCTUATION = "+-() ."

    /**
     * Whether [value] looks like a raw phone number rather than a person's name.
     *
     * The fallback key for display-time name resolution: a contact-only file-name template has no
     * `{phone_number}` to parse, and when no contact was resolved at record time the formatter baked
     * the number into the contact slot ([RecordingFileNameFormatter]) — so when that slot is itself a
     * number, the list can still resolve it live. Conservative on purpose: a real name must never be
     * sent to PhoneLookup, so every character has to be a digit or ordinary number punctuation, with
     * at least [MIN_NUMBER_DIGITS] digits present.
     */
    internal fun looksLikePhoneNumber(value: String?): Boolean {
        val s = value?.trim().orEmpty()
        if (s.isEmpty()) return false
        if (s.any { !it.isDigit() && it !in PHONE_PUNCTUATION }) return false
        return s.count { it.isDigit() } >= MIN_NUMBER_DIGITS
    }

    private fun toItem(doc: DocumentFile): RecordingItem {
        val name = doc.name ?: "recording"
        val parsed = parseName(name)
        return RecordingItem(
            uri = doc.uri,
            displayName = name,
            sizeBytes = doc.length().coerceAtLeast(0L),
            lastModified = doc.lastModified().coerceAtLeast(0L),
            direction = parsed.direction,
            displayDate = parsed.displayDate,
            startedAtMillis = parsed.startedAtMillis,
            number = parsed.number,
            contactName = parsed.contactName,
            voipApp = parsed.voipApp,
            isImported = parsed.isImported
        )
    }

    /** Filename marker for a VoIP recording (see VoipRecordingCoordinator). */
    private const val VOIP_TOKEN = "voip"

    /** The same marker carrying the app, as "voip-WhatsApp"; keeps the app out of the caller's slot. */
    private const val VOIP_APP_PREFIX = "$VOIP_TOKEN-"

    // -------- Best-effort name parsing

    internal data class ParsedName(
        val direction: RecordingDirection?,
        val displayDate: String?,
        val startedAtMillis: Long? = null,
        val number: String?,
        /** Set only for VoIP recordings, which carry a name rather than a number. */
        val contactName: String? = null,
        /** The app the VoIP call was made in (e.g. "WhatsApp"), when it could be determined. */
        val voipApp: String? = null,
        /** True for an imported file; see [ImportedRecording]. */
        val isImported: Boolean = false
    )

    /**
     * Best-effort parse of the default template "{date}_{direction}_{phone_number}".
     * {date} is "yyyyMMdd_HHmmss.SSSZ" (which itself contains an underscore), {direction} is
     * "in"/"out". We split on '_' and look for the in/out token as an anchor; everything before it
     * (joined) is the date, everything after it is the number. If the layout doesn't match, all
     * fields are null and the UI shows the raw name.
     */
    internal fun parseName(displayName: String): ParsedName {
        val base = displayName.substringBeforeLast('.')
        val parts = base.split('_')

        // An imported file uses "{date}_import[_{label}]". It is NOT a call: there is no number, no
        // direction and nobody on the other end, and none of those is invented here. What it has is a
        // date — the date it was imported — and the label it was given, which goes where a contact
        // name goes because it is the nearest thing to one and is what recognises the row.
        //
        // Asked of ImportedRecording rather than matched here, because the marker is read by SLOT and
        // not by search: a contact called "Important" or a VoIP app named "Import" must never claim
        // the branch, and that rule has to live in exactly one place. It also computes the stamp,
        // which this parser cannot: a call's date ends at the in/out anchor, and an import has none.
        if (ImportedRecording.isImported(displayName)) {
            val rawDate = ImportedRecording.stampTokenOf(displayName).orEmpty()
            return ParsedName(
                direction = null,
                displayDate = formatDate(rawDate),
                startedAtMillis = parseStartedAt(rawDate),
                number = null,
                contactName = ImportedRecording.labelOf(displayName),
                voipApp = null,
                isImported = true,
            )
        }

        // The "Honor / Huawei phone app" preset (#56): "{name}@{number}_{yyyyMMddHHmmss}". Matched whole and
        // first, because neither its date nor its separators look like any other preset's.
        HONOR_NAME.matchEntire(base)?.let { m ->
            val (name, number, rawDate) = m.destructured
            return ParsedName(
                direction = null,
                displayDate = formatDate(rawDate),
                startedAtMillis = parseStartedAt(rawDate),
                number = number.ifBlank { null },
                // An unsaved caller's number is repeated as the name (without its '+'); showing it twice says nothing.
                contactName = name.ifBlank { null }?.takeUnless { it == number || it == number.removePrefix("+") },
            )
        }

        // VoIP recordings use "{date}_voip[_{caller}]": there is no call-log entry behind them, so
        // there is no number and no reliable direction — but there IS often a name from the call
        // notification. Without this branch the whole raw filename is shown, which is far too long to
        // read in the list.
        val voipIndex = parts.indexOfFirst { it == VOIP_TOKEN || it.startsWith(VOIP_APP_PREFIX) }
        if (voipIndex > 0) {
            // An in/out token right before the marker is the app call's direction (BabApps item 113),
            // written only when the calling app's notification proved it. Read by position, so it can
            // never be mistaken for the caller, and absent for every older name.
            val before = parts.subList(0, voipIndex)
            val voipDirection = when (before.lastOrNull()) {
                "in" -> RecordingDirection.INCOMING
                "out" -> RecordingDirection.OUTGOING
                else -> null
            }.takeIf { before.size > 1 }
            val rawDate = (if (voipDirection != null) before.dropLast(1) else before).joinToString("_")
            val extras = parts.subList(voipIndex + 1, parts.size)
            val marker = parts[voipIndex]

            // Current grammar is "{date}_voip-{App}[_{caller}]": the app rides on the marker itself, so
            // an app with no caller ("_voip-Signal") can never be misread as a caller with no app.
            // That ambiguity was real — a Signal call showed no app badge because its lone token was
            // taken for the contact's name.
            val voipApp: String?
            val caller: String?
            if (marker.startsWith(VOIP_APP_PREFIX)) {
                voipApp = marker.removePrefix(VOIP_APP_PREFIX).ifBlank { null }
                caller = extras.joinToString("_").ifBlank { null }
            } else {
                // Legacy "{date}_voip[_{App}][_{caller}]", still on disk from earlier builds. The two
                // cannot be told apart with a single token; reading it as the caller loses a badge,
                // whereas the reverse would put a stranger's name where the app belongs.
                voipApp = extras.getOrNull(0)?.takeIf { extras.size >= 2 }
                caller = when {
                    extras.isEmpty() -> null
                    extras.size == 1 -> extras[0]
                    else -> extras.drop(1).joinToString("_")
                }?.ifBlank { null }
            }
            return ParsedName(
                direction = voipDirection,
                displayDate = formatDate(rawDate),
                startedAtMillis = parseStartedAt(rawDate),
                number = null,
                contactName = caller,
                voipApp = voipApp,
            )
        }

        val dirIndex = parts.indexOfFirst { it == "in" || it == "out" }
        if (dirIndex <= 0) return parseByDate(base)

        val direction = when (parts[dirIndex]) {
            "in" -> RecordingDirection.INCOMING
            "out" -> RecordingDirection.OUTGOING
            else -> null
        }
        // Text typed before the date in a custom template ("{contact_name}_{day}_{time}_{direction}") must not
        // be read as part of the date: take the stamp out of what precedes the marker.
        val beforeMarker = parts.subList(0, dirIndex).joinToString("_")
        val rawDate = DATE_TOKEN.find(beforeMarker)?.value ?: beforeMarker
        val number = parts.subList(dirIndex + 1, parts.size).joinToString("_").ifBlank { null }
        return ParsedName(direction, formatDate(rawDate), parseStartedAt(rawDate), number)
    }

    /**
     * A carrier call whose file name has no in/out marker, so its direction must come from the call log.
     * Not an app call (legacy "_voip" names carry no app either, so [RecordingItem.voipApp] cannot tell)
     * and not an import: neither is in the call log, and a phone call at the same minute must not lend
     * them its arrow.
     */
    /**
     * Adds the SIM each phone call used, when the opt-in setting is on. Read from the call log at list time,
     * so recordings made before the setting was turned on get a label too and nothing is stored. App calls
     * and imports never get one: they are not in the call log, and a carrier call at the same minute must
     * not lend them its SIM.
     */
    private fun withSimLabels(context: Context, rows: List<RecordingItem>): List<RecordingItem> {
        if (!AppPreferences(context).isShowSimLabelEnabled()) return rows
        val starts = rows.filter { isCarrierCall(it.displayName) }.mapNotNull { it.startedAtMillis }
        if (starts.isEmpty()) return rows
        val calls = PhoneCallReader.since(context, starts.min() - PhoneCallMatch.TOLERANCE_MS)
        if (calls.isEmpty()) return rows
        val resolver = SimLabels.Resolver(context, context.getString(R.string.sim_label_word))
        return rows.map { row ->
            val start = row.startedAtMillis
            if (start == null || !isCarrierCall(row.displayName)) return@map row
            val call = PhoneCallMatch.nearest(calls, start) ?: return@map row
            resolver.simFor(call.accountComponent, call.accountId)?.let { row.copy(simLabel = it.label) } ?: row
        }
    }

    /** A phone (carrier) call recording: not an app call and not an imported file. */
    internal fun isCarrierCall(displayName: String): Boolean {
        if (ImportedRecording.isImported(displayName)) return false
        val parts = displayName.substringBeforeLast('.').split('_')
        return parts.none { it == VOIP_TOKEN || it.startsWith(VOIP_APP_PREFIX) }
    }

    internal fun isCarrierCallWithoutDirection(displayName: String): Boolean {
        if (ImportedRecording.isImported(displayName)) return false
        val parts = displayName.substringBeforeLast('.').split('_')
        if (parts.any { it == VOIP_TOKEN || it.startsWith(VOIP_APP_PREFIX) }) return false
        return parts.none { it == "in" || it == "out" }
    }

    /**
     * The presets with no in/out marker — "Contact · Number · Date" and the four others added in 2.4.5.
     *
     * Anchored on the DATE instead, wherever it sits: it is the one token whose shape is fixed. What is
     * left is the number (whatever passes [looksLikePhoneNumber]) and the contact name (everything else,
     * underscores and all). Before this, these names read as nothing at all, and the user lost the
     * direction arrow, merging, search and live name fill-in (field report 2026-10-19). The direction
     * itself is not in these names; the list recovers it from the call log.
     */
    private fun parseByDate(base: String): ParsedName {
        val match = DATE_TOKEN.find(base) ?: return ParsedName(null, null, null, null)
        val rawDate = match.value
        val rest = (base.substring(0, match.range.first) + "_" + base.substring(match.range.last + 1))
            .split('_').filter { it.isNotBlank() }
        val numberIndex = rest.indexOfFirst { looksLikePhoneNumber(it) }
        val number = rest.getOrNull(numberIndex)
        val name = rest.filterIndexed { i, _ -> i != numberIndex }.joinToString("_").ifBlank { null }
        return ParsedName(
            direction = null,
            displayDate = formatDate(rawDate),
            startedAtMillis = parseStartedAt(rawDate),
            number = number,
            contactName = name,
        )
    }

    /** "{name}@{number}_{yyyyMMddHHmmss}" — greedy name, so a name holding an '@' splits on the last one. */
    private val COMPACT_DATE = Regex("""\d{14}""")

    private val HONOR_NAME = Regex("""(.*)@(\+?\d*)_(\d{14})""")

    /** "yyyyMMdd_HHmmss[.SSS][±hhmm]", as RecordingFileNameFormatter writes it — never starting or ending inside a longer run of digits, so a phone number beside it cannot donate its tail. */
    private val DATE_TOKEN = Regex(
        """(?<!\d)(?:\d{8}_\d{6}(?:\.\d{3})?(?:[+-]\d{4})?|${FileNameStamp.PAIR_PATTERN})(?!\d)"""
    )

    /**
     * Reformats the raw "yyyyMMdd_HHmmss.SSSZ" date token into a friendlier "yyyy-MM-dd HH:mm".
     * Falls back to the raw token if it doesn't match the expected shape.
     */
    /**
     * Parses the raw "yyyyMMdd_HHmmss.SSSZ" filename token into epoch millis, for relative dates in
     * the UI and for matching a recording to its call-log entry.
     *
     * The offset form is tried FIRST and matters: a recording made abroad, or before a DST change,
     * carries the offset it was made at, and reading it as local time would shift the call by hours
     * and match it to the wrong call-log entry — or to none.
     */
    private fun parseStartedAt(rawDate: String): Long? {
        val token = rawDate.trim().ifBlank { return null }.let { FileNameStamp.normalize(it) ?: it }
        for (pattern in arrayOf("yyyyMMdd_HHmmss.SSSZ", "yyyyMMdd_HHmmss.SSS", "yyyyMMdd_HHmmss", "yyyyMMddHHmmss")) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(token)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return null
    }

    private fun formatDate(raw: String): String? {
        // A {day}/{time} stamp ("2026-11-12_14-35-20") reads as the same two segments once its dashes are gone.
        val rawDate = FileNameStamp.normalize(raw) ?: raw
        // Expected shape: yyyyMMdd_HHmmss(.SSSZ)?  take the yyyyMMdd and HHmmss segments.
        // The Honor preset's yyyyMMddHHmmss is the same two segments without the '_'.
        val segments = if (COMPACT_DATE.matches(rawDate)) listOf(rawDate.take(8), rawDate.drop(8)) else rawDate.split('_')
        if (segments.size < 2) return rawDate.ifBlank { null }
        val day = segments[0]
        val time = segments[1].substringBefore('.')
        if (day.length != 8 || time.length < 4) return rawDate
        return buildString {
            append(day.substring(0, 4)).append('-')
            append(day.substring(4, 6)).append('-')
            append(day.substring(6, 8)).append(' ')
            append(time.substring(0, 2)).append(':')
            append(time.substring(2, 4))
        }
    }
}
