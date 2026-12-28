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
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.FileNameStamp
import com.baba.callvault.utils.VoicemailLabel
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.utils.safelog.SafeLine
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

    /** Friendly day format used for the Date facet keys (e.g. "Jun 11, 2026"). Thread-safe, unlike the SimpleDateFormat it replaces (G11 §3.1). */
    private val DAY_KEY_FORMAT = java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

    /**
     * Derives a stable day key for a recording, used by the Home "Date" filter facet. Prefers the
     * date encoded in [RecordingItem.displayDate] (whose shape is "yyyy-MM-dd HH:mm"), read with no zone involved; when that is
     * absent or unparsable, falls back to formatting [RecordingItem.lastModified] in the phone's CURRENT zone (read per call, so a
     * file's day follows the zone after the user travels: a deliberate difference from the old class-load zone). The same key is
     * used both to build the option list and to match the active filter, so they always agree. Safe on any thread.
     */
    fun dayKey(item: RecordingItem): String {
        // displayDate is "yyyy-MM-dd HH:mm" — turn the date part into the friendly day label.
        val raw = item.displayDate?.substringBefore(' ')?.takeIf { it.length == 10 }
        if (raw != null) {
            runCatching { return DAY_KEY_FORMAT.format(java.time.LocalDate.parse(raw)) }
        }
        return DAY_KEY_FORMAT.format(java.time.Instant.ofEpochMilli(item.lastModified).atZone(java.time.ZoneId.systemDefault()))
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
    /**
     * The catalog rows the library shows: every row but the 2.5.1 originals a "(repaired)" copy stands for (G02-E2, design §5c step 6),
     * as hidden merge parts are left out. Their rows stay in the catalog, so a rescan knows the files. Display-only: a failed read
     * shows them (logged) rather than hiding real recordings.
     */
    internal suspend fun visibleRows(context: Context, rows: List<RecordingEntry>): List<RecordingEntry> {
        return SupersededOriginals.withoutForDisplay(context, rows) { it.displayName }
    }

    suspend fun listRecordings(context: Context): List<RecordingItem> = listRecordings(context, ListPassSeams.APP)

    /**
     * Tests only: the list pass's own length probe (ms) and budget clock, passed per call. A test that counts this pass's probes
     * needs them here rather than in [durationProbe], which the [DurationBackfillWorker] the pass enqueues also reads: that worker runs
     * on its own thread and probed the rows left over into the same counter (BabApps #470). [ListPassSeams.APP] is the app's path.
     */
    @androidx.annotation.VisibleForTesting
    internal class ListPassSeams(val probe: ((Context, Uri) -> Long)? = null, val clock: (() -> Long)? = null) {
        companion object { val APP = ListPassSeams() }
    }

    @androidx.annotation.VisibleForTesting
    internal suspend fun listRecordings(context: Context, seams: ListPassSeams): List<RecordingItem> = withContext(Dispatchers.IO) {
        runCatching {
            // The seed decision only (G16 §3.3): the walk itself runs in CatalogSeedWorker, never on this path.
            CatalogSeed.onListLoad(context)
            // Sidecar rows that Drive sync created in earlier versions (BabApps item 6).
            RecordingCatalog.removeStaleSidecarRows(context)

            val items = visibleRows(context, RecordingCatalog.all(context)).mapNotNull { toItem(it) }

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
            val callLog = CallLogLength.read(context, CallLogLength.startsToAsk(items.map { it.displayName to it.startedAtMillis }))
            // A merged recording keeps the timestamp of the call it began with, so the system call
            // log answers for that ONE call — 5 minutes for a conversation that is now twenty-five.
            // The log cannot know about merging, so for these the stored length is the only truth.
            val mergedNames = runCatching {
                RecordingDatabase.get(context).mergePartDao().allMergedNames().toSet()
            }.getOrDefault(emptySet())

            var probes = 0
            // At most 20 probes or 1500 ms per pass (G16 §3.3); the rest goes to DurationBackfillWorker.
            val budget = DurationBackfill.Budget(seams.clock ?: android.os.SystemClock::elapsedRealtime)
            var leftForBackfill = 0
            val startedAtNs = System.nanoTime()

            items.map { item ->
                val logged = item.startedAtMillis?.let { callLog[it] }
                // The one call-log rule, shared with the backfill (carrier calls only, N2-086).
                val fromCallLog = CallLogLength.forRow(item.displayName, item.startedAtMillis, callLog, mergedNames)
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
                val localUri = item.localUri
                val seconds = when {
                    // The recording's own stored length (a rescue, an import, a merge, an earlier probe) wins: the call
                    // log knows only the call it logged, not a file that holds more or less (review N9).
                    known != null -> known
                    // The one selection rule, shared with the backfill: only a device copy is read.
                    localUri == null || !DurationBackfill.needsProbe(item.durationSeconds, fromCallLog, hasLocalCopy = true) -> null
                    // A file whose length could not be read is not opened again on every pass (R46): it is
                    // marked by size and modified time and tried again when either changes or after a wait.
                    DurationBackfill.failedProbes.shouldSkip(
                        item.displayName, item.sizeBytes, item.lastModified, android.os.SystemClock.elapsedRealtime()
                    ) -> null
                    // Over this pass's budget: the backfill worker reads it, in batches, off the list path.
                    !budget.allows() -> {
                        leftForBackfill++
                        null
                    }
                    else -> {
                        budget.spend()
                        probes++
                        // A failed read stays uncached, so a transient failure cannot become a permanent wrong answer.
                        DurationBackfill.probeOne(
                            context, item.displayName, localUri, item.sizeBytes, item.lastModified, android.os.SystemClock.elapsedRealtime(),
                            probe = { uri ->
                                val probeStartedAt = android.os.SystemClock.elapsedRealtime()
                                val probedMs = (seams.probe ?: durationProbe ?: AudioDecoder::durationMs)(context, uri)
                                // Logging only: a probe over two seconds is what stalls the one-piece list emit.
                                val slow = CallEndLog.slowRowProbe(
                                    item.displayName, item.sizeBytes, android.os.SystemClock.elapsedRealtime() - probeStartedAt, probedMs
                                )
                                if (slow != null) {
                                    val slowLine: SafeLine = slow
                                    CallEndLog.record(context, slowLine)
                                }
                                probedMs
                            },
                        ) { name, s -> RecordingCatalog.setDuration(context, name, s) }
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
                AppLogger.i(TAG, "Listed ${it.size} recordings in ${ms}ms ($probes duration probe(s), $leftForBackfill left for the backfill)")
                if (leftForBackfill > 0) DurationBackfillWorker.enqueue(context)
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
    internal fun toItem(entry: RecordingEntry): RecordingItem? {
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

    /** Tests only: the length probe (ms). Null (the real [AudioDecoder.durationMs]) in the app. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var durationProbe: ((Context, Uri) -> Long)? = null

    /** Tests only: the call log read (start time -> match). Null (the real [CallDurationLookup.matchesFor]) in the app. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var callLogOverride: ((Context, List<Long>) -> Map<Long, CallDurationLookup.CallMatch>)? = null

    /**
     * What the seed walks ([CatalogSeedWorker], G16 §3.3), per [target] (the rules of the old one-time scan, unchanged): the device
     * folder for every target, taking only imports from it in Drive-only mode ([seedsFromDevice]); in Drive-only mode the Drive folder
     * as the source of truth; in Both mode the Drive folder only ANNOTATES names found on the device (a Drive-only name there is a
     * stale-listing phantom). A folder [list] cannot read (null) is an unknown part, and so is the Drive part when [driveAllowed] is false
     * (no validated network). No Drive document is ever opened.
     */
    internal fun seedPlan(
        target: StorageTarget,
        deviceFolder: Uri?,
        driveFolder: Uri?,
        driveAllowed: Boolean,
        trash: com.baba.callvault.data.trash.TrashedKeys.Snapshot = com.baba.callvault.data.trash.TrashedKeys.Snapshot.EMPTY,
        list: (Uri) -> List<RecordingItem>?,
    ): SeedPlan {
        val byName = LinkedHashMap<String, RecordingEntry>()
        val unknown = ArrayList<String>()
        // #539: a call in the trash (by name, or a document the trash holds) is never seeded back into the library.
        fun inTrash(item: RecordingItem) = trash.holdsName(item.displayName) || trash.holdsDocument(item.uri)
        if (deviceFolder != null) {
            val items = list(deviceFolder)
            if (items == null) unknown += PART_DEVICE
            for (item in items.orEmpty()) {
                if (!seedsFromDevice(target, item.displayName) || inTrash(item)) continue
                byName.putIfAbsent(
                    item.displayName,
                    RecordingEntry(item.displayName, localUri = item.uri.toString(), localSizeBytes = item.sizeBytes.takeIf { it > 0L }, lastModified = item.lastModified, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.FOUND),
                )
            }
        }
        if (target != StorageTarget.LOCAL && driveFolder != null) {
            val items = if (driveAllowed) list(driveFolder) else null
            // No validated network is not a failure of the folder: its own reason, never counted against the tries (round 3).
            if (items == null) unknown += if (driveAllowed) PART_DRIVE else SeedPlan.DRIVE_OFFLINE
            for (item in items.orEmpty()) {
                if (inTrash(item)) continue
                val size = item.sizeBytes.takeIf { it > 0L }
                if (target == StorageTarget.DRIVE) {
                    byName.putIfAbsent(
                        item.displayName,
                        RecordingEntry(item.displayName, driveUri = item.uri.toString(), driveSizeBytes = size, lastModified = item.lastModified, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.DRIVE_SEEN),
                    )
                } else {
                    val existing = byName[item.displayName] ?: continue
                    byName[item.displayName] = existing.copy(driveUri = item.uri.toString(), driveSizeBytes = size)
                }
            }
        }
        return SeedPlan(byName.values.toList(), unknown)
    }

    /** [seedPlan] for the current settings: one query per folder; the Drive part only on a validated network. */
    internal suspend fun seedPlan(context: Context): SeedPlan {
        val prefs = AppPreferences(context)
        // An unreadable trash is UNKNOWN: nothing is seeded this run, and the seed waits without a counted try (review M9).
        val trash = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(context) ?: run {
            com.baba.callvault.system.storage.TrashStampGate.unknown(context, com.baba.callvault.system.storage.TrashStampGate.Reader.SEED)
            return SeedPlan(emptyList(), listOf(SeedPlan.TRASH_UNREADABLE))
        }
        return seedPlan(
            target = prefs.getStorageTarget(),
            deviceFolder = prefs.getRecordingFolderUri(),
            driveFolder = prefs.getDriveFolderUri(),
            driveAllowed = com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.system.storage.DocumentProbe.networkValidated(context) }.getOrDefault(false),
            list = { enumerateFolderOrNull(context, it) },
            trash = trash,
        )
    }

    /**
     * #539: writes one seed batch, re-checking the trash under the delete lock right before the write (the plan's snapshot is from
     * the walk's start): a call trashed meanwhile, by name or by a document the trash holds, is left out. Null when the trash cannot
     * be read: nothing is written (unknown means keep out), and the seed tries again.
     */
    internal suspend fun seedBatchUnlessTrashed(context: Context, batch: List<RecordingEntry>): List<String>? =
        RecordingDeleter.withDeleteLock {
            val trash = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(context) ?: run {
                com.baba.callvault.system.storage.TrashStampGate.unknown(context, com.baba.callvault.system.storage.TrashStampGate.Reader.SEED)
                return@withDeleteLock null
            }
            RecordingCatalog.seedBatch(context, com.baba.callvault.data.merge.AdoptionGuard.seedable(context, com.baba.callvault.system.storage.TrashStampGate.seedable(context, trash, batch)))
        }

    private const val PART_DEVICE = "device"
    private const val PART_DRIVE = "drive"

    /**
     * Deletes the recording represented by [item] everywhere the app surfaces it: the [item]'s own
     * single-document URI, plus any same-named child in the device folder
     * ([AppPreferences.getRecordingFolderUri]) and the Drive folder ([AppPreferences.getDriveFolderUri]).
     * Best-effort and never throws.
     *
     * @return true if at least one underlying file was deleted.
     */
    suspend fun deleteRecording(context: Context, item: RecordingItem, stillWanted: (() -> Boolean)? = null): Boolean =
        RecordingDeleter.deleteRecordings(context, listOf(item), stillWanted).deleted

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
    suspend fun deleteRecordings(context: Context, items: List<RecordingItem>) {
        RecordingDeleter.deleteRecordings(context, items)
    }

    /**
     * Deletes ONLY the single file at [uri] (one physical copy), via
     * [DocumentFile.fromSingleUri]. Unlike [deleteRecording], this does NOT touch same-named copies
     * in the other folder — it is used to delete just the Device or just the Drive copy of a BOTH
     * recording. Best-effort and never throws.
     *
     * @return true if the file was deleted, false otherwise (missing, no permission, or error).
     */
    suspend fun deleteFile(context: Context, uri: Uri): Boolean =
        RecordingDeleter.deleteCopies(context, listOf(uri)).deleted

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

    /** Which copy [uri] is, by the folder it is under; "local" when it cannot be told. */
    internal fun copyLabelOf(context: Context, uri: Uri): String = copyOf(context, uri)

    private fun copyOf(context: Context, uri: Uri): String {
        val drive = AppPreferences(context).getDriveFolderUri()?.toString() ?: return DeleteLog.LOCAL
        return if (uri.toString().startsWith(drive.substringBefore("/document/"))) DeleteLog.DRIVE else DeleteLog.LOCAL
    }

    /**
     * Deletes the single document at [uri] and logs the outcome (deleted, refused or threw); never throws.
     *
     * With a [check] (the user's delete, its Retry and the pending-delete drain), a DEVICE copy that does not answer PRESENT is judged
     * with the rescan's two proofs (BabApps #557): ABSENT only when its own folder lists without the name AND the document says it is
     * missing; FOLDER_UNREADABLE when that folder cannot be listed; UNKNOWN otherwise. [catalogName] is the catalog's name of the copy.
     * Without a check (the retention sweep, which acts on DELETED only) the answer is the probe's alone, as before.
     */
    internal fun deleteOne(context: Context, uri: Uri, copy: String, check: DeviceCopyCheck? = null, catalogName: String? = null): DeleteLog.Outcome {
        var name: String? = null
        return try {
            // The provider is asked directly: DocumentFile.exists() would read any provider error as "gone", and the caller removes
            // the user's data for a gone copy. An answer that is not a clear yes or no is UNKNOWN and the copy counts as surviving.
            val doc = DocumentFile.fromSingleUri(context, uri)
            val answer = DocumentProbe.probe(context, uri)
            val state = if (check != null && copy == DeleteLog.LOCAL) check.judge(uri, catalogName, answer) else null
            when {
                state == DeviceCopyState.GONE -> DeleteLog.Outcome.ABSENT
                state == DeviceCopyState.FOLDER_UNREADABLE -> DeleteLog.Outcome.FOLDER_UNREADABLE
                state == DeviceCopyState.UNKNOWN -> DeleteLog.Outcome.UNKNOWN
                answer.state == DocState.MISSING -> DeleteLog.Outcome.ABSENT
                answer.state == DocState.UNKNOWN -> DeleteLog.Outcome.UNKNOWN
                else -> {
                    name = doc?.name
                    if (doc != null && doc.delete()) DeleteLog.Outcome.DELETED else DeleteLog.Outcome.REFUSED
                }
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
     * One SAF folder's recordings, in ONE provider query ([SafHelper.listFolder], G16 §3.2, #381), or null when the folder could
     * not be listed (no cursor, a throw, or still loading): "unknown", never "empty". For callers that must tell the two apart, such
     * as the retention sweep's "kept for Drive" count (review N3) and the seed. Never throws.
     *
     * Phantom defense lives elsewhere: in Both mode a Drive-only name (a stale Google Drive listing's "phantom") is never surfaced,
     * because the device folder is authoritative. No document is opened here: that makes the Google Drive app raise its own
     * "synchronization issue" toast. The listing's own columns drop obviously dead or empty entries ([isRecordingEntry]).
     */
    internal fun enumerateFolderOrNull(context: Context, folderUri: Uri): List<RecordingItem>? {
        val listing = SafHelper.listFolder(context, folderUri) ?: run {
            AppLogger.w(TAG, "A folder could not be listed; reporting it as unknown, not empty")
            return null
        }
        return listing.entries.filter(::isRecordingEntry).map(::toItem)
    }

    /**
     * [enumerateFolderOrNull] for the callers that keep the old answer: an empty list when the folder could not be listed (logged).
     * Safe for DeviceFolderRescan, where every missing row still needs its own `isGone` proof.
     */
    internal fun enumerateFolder(context: Context, folderUri: Uri): List<RecordingItem> =
        enumerateFolderOrNull(context, folderUri) ?: run {
            AppLogger.w(TAG, "A folder could not be listed; walked as empty this time")
            emptyList()
        }

    /**
     * Whether one listing entry is a recording, with today's DocumentFile filter kept row by row (T11): `isFile` and the MIME half of
     * `canRead` (a MIME type that is neither empty nor a directory); `isAudio` (the extension, else an `audio/` MIME type); `exists`
     * (it is a row of the listing, the grant allowed the listing); `length() > 0` (an unknown size reads as 0, as COLUMN_SIZE did).
     * A dot-name or staging name never reaches here ([SafHelper.listFolder] drops it).
     */
    internal fun isRecordingEntry(e: SafHelper.FolderListing.Entry): Boolean {
        val mime = e.mime
        if (mime.isNullOrEmpty() || mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) return false
        if (!isAudioName(e.name) && !mime.startsWith("audio/")) return false
        return (e.size ?: 0L) > 0L
    }

    /**
     * Whether [displayName] alone is enough to call a file audio.
     *
     * The extension half of [isRecordingEntry], provable without a listing. It is the half that matters: the MIME fallback depends
     * on a provider reporting a useful type, and several file managers report `application/octet-stream` for a perfectly good `.mp3`.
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

    private fun toItem(e: SafHelper.FolderListing.Entry): RecordingItem {
        val parsed = parseName(e.name)
        return RecordingItem(
            uri = e.uri,
            displayName = e.name,
            sizeBytes = (e.size ?: 0L).coerceAtLeast(0L),
            lastModified = (e.mtime ?: 0L).coerceAtLeast(0L),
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
        // An app call named by the custom template (#560) reads with the template it was written under, before any token rule.
        AppCallNames.parse(displayName)?.let { return it }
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

        return CallFileNameParser.parse(base, parts)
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

    /** A phone (carrier) call recording: not an app call (by its `_voip` token, or its #560 mark) and not an imported file. */
    internal fun isCarrierCall(displayName: String): Boolean =
        !ImportedRecording.isImported(displayName) && !hasVoipToken(displayName) && AppCallNames.markOf(displayName) == null

    internal fun isCarrierCallWithoutDirection(displayName: String): Boolean =
        isCarrierCall(displayName) && displayName.substringBeforeLast('.').split('_').none { it == "in" || it == "out" }

    /** The app-call token every `_voip` name carries, read by slot: a whole `_` token `voip` or `voip-App`. */
    internal fun hasVoipToken(displayName: String): Boolean =
        displayName.substringBeforeLast('.').split('_').any { it == VOIP_TOKEN || it.startsWith(VOIP_APP_PREFIX) }

    /** "{name}@{number}_{yyyyMMddHHmmss}" — greedy name, so a name holding an '@' splits on the last one. */
    private val COMPACT_DATE = Regex("""\d{14}""")

    private val HONOR_NAME = Regex("""(.*)@(\+?\d*)_(\d{14})""")

    /** "yyyyMMdd_HHmmss[.SSS][±hhmm]", as RecordingFileNameFormatter writes it — never starting or ending inside a longer run of digits, so a phone number beside it cannot donate its tail. */
    internal val DATE_TOKEN = Regex(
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
    internal fun parseStartedAt(rawDate: String): Long? {
        val token = rawDate.trim().ifBlank { return null }.let { FileNameStamp.normalize(it) ?: it }
        for (pattern in arrayOf("yyyyMMdd_HHmmss.SSSZ", "yyyyMMdd_HHmmss.SSS", "yyyyMMdd_HHmmss", "yyyyMMddHHmmss")) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(token)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return null
    }

    internal fun formatDate(raw: String): String? {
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
