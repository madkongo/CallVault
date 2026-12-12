/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import android.content.Context
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.DriveCatalogRepair
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.UntrackedRecordings
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/**
 * Daily sweep that permanently deletes recordings older than the configured retention period. Reads the
 * Room catalog (the source of truth for the Home list) and applies retention PER COPY: device copies use
 * [AppPreferences.getRetentionLocalDays], Drive copies use [AppPreferences.getRetentionDriveDays] (0 =
 * keep forever). Age is measured from each entry's recorded timestamp ([lastModified]).
 *
 * Deletion goes through [RecordingsRepository.deleteFile], which removes the SAF file and clears that copy
 * from the catalog ONLY once the file is actually gone (dropping the row when no copy remains). Robust by
 * design: entries with an unknown age are never deleted; a failed delete (e.g. Drive offline) keeps its
 * catalog entry and is retried on the next daily run.
 *
 * **It also sweeps what the catalog has lost.** Walking the catalog alone made a bookkeeping gap into a
 * permanent exemption: a file we had no entry for was never considered, so it sat in the folder for ever
 * regardless of its age, and one device had accumulated 131 of them. The setting promises a daily check of
 * the recording folders, so the folders are what gets checked — see [UntrackedRecordings], which also
 * explains why only names CallVault itself writes are eligible.
 */
class RetentionSweepWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    /** G16 §5.3 (#344): this run's gap lines, always on. Observation only: it never stops, skips or shortens a pass. */
    private val gap by lazy {
        WorkerGapLog.typed(
            "retention", { RescueLog.usb(applicationContext, it) },
            WorkerGapLog.PrefsFreezeStore(applicationContext),
        )
    }

    /**
     * Row 27 (BabApps #528): copies kept this run only because the OTHER storage folder's marks protect them, or could not be read.
     * Counted per run and logged always-on once, so a kept copy is never silent. A worker instance runs once, so plain fields are enough.
     */
    private var keptByOtherMark = 0
    private var keptByOtherUnknown = 0

    override suspend fun doWork(): Result {
        // G09-A F2: no retention at all this run (age, size cap, untracked pass, orphan sidecars) while frozen.
        if (FreezeGate.holds(applicationContext, FrozenConsumer.RETENTION)) return Result.success()
        // Q36 (round 4): one same-run metadata check per phone-copy delete, through one copier for the run.
        val stillThere = DriveStillThere(applicationContext)
        try {
            return sweepOnce(stillThere)
        } finally {
            stillThere.logOnce()
            stillThere.close()
            gap.finish()
        }
    }

    private suspend fun sweepOnce(stillThere: DriveStillThere): Result {
        val prefs = AppPreferences(applicationContext)
        // Before any pass trusts a Drive size: sizes stamped before review C7 were the device's own. Until that clear
        // has succeeded, no device copy is deleted at all (age or cap): the old sizes would vouch for them.
        val sizesTrusted = RecordingCatalog.forgetUnconfirmedDriveSizesOnce(applicationContext)
        if (!sizesTrusted) {
            AppLogger.w(TAG, "Old Drive sizes could not be cleared yet; deleting no device copy this run")
        }
        val localDays = prefs.getRetentionLocalDays()
        val driveDays = prefs.getRetentionDriveDays()
        val capBytes = prefs.getStorageCapBytes()
        // The size cap is a second, independent reason to sweep. Testing only the day counts here is
        // what would have made a cap-only setup do nothing at all, for ever, while showing as on.
        if (localDays <= 0 && driveDays <= 0 && capBytes <= 0L) {
            AppLogger.i(TAG, "Retention off and no size cap; nothing to sweep.")
            SilentFailureNotifier.updateRetentionWaitingForDrive(applicationContext, 0)
            UnprovenKept.record(applicationContext, 0, 0L) // nothing is being kept alone while retention and the cap are off
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val localCutoff = RetentionPolicy.cutoffFor(localDays, now)
        val driveCutoff = RetentionPolicy.cutoffFor(driveDays, now)

        // A Drive reference minted under a grant we no longer hold can be neither used nor noticed —
        // the catalog pass fails on it for ever while the untracked pass skips the file as already
        // known. Repair those first, so both halves below see a catalog that matches reality.
        DriveCatalogRepair.reconcile(applicationContext)
        // Copies deleted in Drive itself: the presence pass, enqueued as its own worker when due (G16 §3.1), never run inline here.
        com.baba.callvault.data.recordings.DrivePresenceWorker.enqueueIfDue(applicationContext)

        var deletedLocal = 0
        var deletedDrive = 0
        // Age here is the catalog's `lastModified`, and nothing about an entry says how it got there.
        // So whatever catalogues an import MUST stamp it with the time it was imported, never with the
        // date the audio was originally recorded: a two-year-old voice note brought in to transcribe
        // would arrive already expired and be deleted by this pass the same night.
        // Starred recordings are never deleted by age either. A failed read must protect everything, as for the
        // size cap below: the age pass sits this run out rather than delete what the user starred to keep.
        // What the user marked, as ONE rule (BabApps #431): the star in the database, a starred sidecar by name or by the
        // file's content key, an unreadable sidecar, a parked starred call's size. A folder whose sidecars cannot be
        // listed yields null, and nothing in that folder is deleted this run.
        val target = prefs.getStorageTarget()
        val mergedNames = mergedNames() ?: run {
            AppLogger.w(TAG, "Could not read which recordings are merges; skipping retention this run")
            return Result.success()
        }
        // Names kept only because Drive holds no proven copy, for the notice (N3); a set, as age and cap overlap.
        val keptForDrive = HashSet<String>()
        var keptUnproven = 0
        var keptForeign = 0
        // Recordings whose last copy this run deletes: their sidecars (.md, .json) are removed once at the end, with
        // one folder listing, not one per copy (C41).
        val orphanedNames = ArrayList<String>()
        suspend fun readCatalogue() = RecordingCatalog.allOrNull(applicationContext)
            // A superseded 2.5.1 original (G02-E2) goes only on the user's "Delete the unplayable original", never by age.
            ?.let { com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(applicationContext, it) { e -> e.displayName } }
        var catalogue = readCatalogue() ?: run {
            // Not "no recordings": an unreadable catalog proves nothing, so this run deletes nothing and leaves the
            // "kept for Drive" notice as it was (review N3).
            AppLogger.w(TAG, "The catalog could not be read; skipping retention this run")
            return Result.success()
        }
        // #539 A3: what the trash holds is the trash's to empty, never retention's. A trashed Drive copy (or a phone copy marked in place)
        // has no catalog row and would look "untracked"; a partial trash keeps a row for the Drive copy it could not take. An unreadable
        // trash is UNKNOWN: this run deletes nothing.
        val trash = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(applicationContext) ?: run {
            TrashStampGate.unknown(applicationContext, TrashStampGate.Reader.RETENTION)
            return Result.success()
        }
        var keptTrashed = 0
        // Round 5 (H1): a call retention or the cap would remove, whose Drive copy has no strong evidence yet (a row from before it
        // existed, or downgraded), gets ONE proof now, bounded; the deletes below still need their same-run check.
        val onDemand = EvidenceOnDemand(applicationContext, stillThere, now)
        if (target != StorageTarget.LOCAL && sizesTrusted) {
            val wanted = catalogue.filter {
                it.localUri != null && RetentionPolicy.agesOut(it.displayName) && RetentionPolicy.isOursToSweep(it, mergedNames) &&
                    (capBytes > 0L || RetentionPolicy.isExpired(it.lastModified, localCutoff))
            }
            if (onDemand.proveAll(wanted) > 0) catalogue = readCatalogue() ?: catalogue
        }
        // Only the sidecars of THIS run's deletion candidates are read (the rest come from the cache), so a night's reads follow the
        // candidates, not the library (round 2, H2). The cap may take any device copy, so with a cap every device call is a candidate.
        val untracked = UntrackedRecordings.find(applicationContext).let { found ->
            fun inTrash(item: RecordingItem) = trash.holdsDocument(item.uri) || trash.holdsName(item.displayName)
            keptTrashed += found.device.count(::inTrash) + found.drive.count(::inTrash)
            found.copy(device = found.device.filterNot(::inTrash), drive = found.drive.filterNot(::inTrash), leftAlone = found.leftAlone.filterNot(::inTrash))
        }
        fun base(name: String) = name.substringBeforeLast('.', name)
        val deviceCandidates = HashSet<String>().apply {
            catalogue.filter { it.localUri != null && (capBytes > 0L || RetentionPolicy.isExpired(it.lastModified, localCutoff)) }.forEach { add(base(it.displayName)) }
            untracked.device.filter { RetentionPolicy.isExpired(it.lastModified, localCutoff) }.forEach { add(base(it.displayName)) }
        }
        val driveCandidates = HashSet<String>().apply {
            catalogue.filter { it.driveUri != null && RetentionPolicy.isExpired(it.lastModified, driveCutoff) }.forEach { add(base(it.displayName)) }
            untracked.drive.filter { RetentionPolicy.isExpired(it.lastModified, driveCutoff) }.forEach { add(base(it.displayName)) }
        }
        // Round 2, L2: foreground only once there is work (a candidate to judge), never on a night with nothing to delete.
        if (deviceCandidates.isNotEmpty() || driveCandidates.isNotEmpty()) goForegroundIfFrozen(now)
        // Row 27: outside device-only mode each folder's marks guard the OTHER folder's copy too, so each folder's sidecars are read
        // for every candidate of either folder (the read budget still bounds it; a sidecar over it is protected, never skipped).
        val readBasesDevice = if (target == StorageTarget.LOCAL) deviceCandidates else deviceCandidates + driveCandidates
        val readBasesDrive = if (target == StorageTarget.LOCAL) driveCandidates else deviceCandidates + driveCandidates
        val keepDevice = DurableKeep.load(applicationContext, prefs.getRecordingFolderUri(), readBases = readBasesDevice)
        val keepDrive = DurableKeep.load(applicationContext, prefs.getDriveFolderUri(), readBases = readBasesDrive)
        // A folder with no keep rule (its sidecars could not be listed) is treated as "everything in it is kept" by isKept(), the
        // untracked pass and the size cap below: nothing is deleted there this run.
        if (keepDevice == null || keepDrive == null) {
            AppLogger.w(TAG, "Could not build the keep rule for a storage folder; nothing is deleted in it this run")
        }
        var stoppedEarly = false
        for (entry in catalogue) {
            gap.tick("age")
            // A stop request ends the loop (R47): the first run on a big library is long, and WorkManager gives a
            // job only so long. What is left is found again by the next daily run.
            if (isStopped) { stoppedEarly = true; break }
            // And the right stamp is only half of it. Once the retention period elapses this pass
            // would delete an import like anything else — except that for a call the Drive copy
            // survives and the row keeps its transcript, while an import has no Drive copy by design.
            // The same delete would therefore destroy the only copy of something the user handed us.
            if (!RetentionPolicy.agesOut(entry.displayName)) continue
            if (trash.holdsName(entry.displayName)) { keptTrashed++; continue }
            // Catalogued is not authored: the rescan lists other apps' audio too (review C10).
            if (!RetentionPolicy.isOursToSweep(entry, mergedNames)) {
                keptForeign++
                continue
            }
            val ts = entry.lastModified
            val localUri = entry.localUri
            if (localUri != null && sizesTrusted && RetentionPolicy.isExpired(ts, localCutoff) &&
                !gap.timed { isKept(keepDevice, entry, localUri, entry.localSizeBytes) }
            ) {
                // In Both/Drive mode the device copy is the only one until Drive holds it at the same size (C7).
                if (!RetentionPolicy.deviceCopyMayGo(target, entry)) {
                    keptUnproven++
                    // The notice names only calls whose Drive copy a proof in this run could NOT confirm (round 5), never merely unproven ones.
                    if (entry.displayName in onDemand.failed) keptForDrive += entry.displayName
                }
                // Q36 (b): the Drive copy is still there, unchanged, by a check of its URI in this run (Device-only: no Drive involved).
                else if (target != StorageTarget.LOCAL && !gap.timed { stillThere.confirms(entry) }) keptUnproven++
                // Row 27: asked last, so the count is of copies kept ONLY for this reason; a mark in the other folder keeps the copy.
                else if (gap.timed { otherFolderKeeps(keepDrive, target, entry, localUri, entry.localSizeBytes) }) Unit
                else if (gap.timed { lockedDelete(entry.displayName, localUri.toUri()) { RecordingsRepository.deleteCopy(applicationContext, localUri.toUri(), orphanedNames) } }) deletedLocal++
            }
            val driveUri = entry.driveUri
            if (driveUri != null && RetentionPolicy.isExpired(ts, driveCutoff) &&
                !gap.timed { isKept(keepDrive, entry, driveUri, entry.driveSizeBytes) } &&
                !gap.timed { otherFolderKeeps(keepDevice, target, entry, driveUri, entry.driveSizeBytes) }
            ) {
                if (gap.timed { lockedDelete(entry.displayName, driveUri.toUri()) { RecordingsRepository.deleteCopy(applicationContext, driveUri.toUri(), orphanedNames) } }) deletedDrive++
            }
        }

        TrashStampGate.skipped(applicationContext, TrashStampGate.Reader.RETENTION, keptTrashed)
        if (stoppedEarly) {
            AppLogger.w(TAG, "Retention sweep was asked to stop; the rest is left for the next run (deletedLocal=$deletedLocal deletedDrive=$deletedDrive)")
            TrashStampGate.skipped(applicationContext, TrashStampGate.Reader.RETENTION, keptForTrashLate)
            gap.timed { RecordingSidecars.deleteOrphanedFor(applicationContext, orphanedNames) }
            logKeptByOtherFolder()
            return Result.success()
        }
        if (keptForeign > 0) {
            AppLogger.i(TAG, "Kept $keptForeign catalogued file(s) nothing proves CallVault wrote")
        }
        // #157: every file this run could not delete for want of proof, counted once: the always-on line, and the count the storage usage
        // line shows. Only a run that looked at everything writes it (a partial run would show a wrong number).
        if (untracked.complete) {
            // A rowless file in both folders is one recording: counted once, by name.
            // A copy in one folder of a recording the catalogue holds by name only for the other is that recording, already counted.
            val rowNames = catalogue.mapTo(HashSet()) { it.displayName }
            val rowless = untracked.leftAlone.filter { it.displayName !in rowNames }.distinctBy { it.displayName }
            RescueLog.usb(applicationContext, SafeLine.of(RescueLines.RETENTION_KEPT_UNPROVEN, Arg.count(keptForeign), Arg.count(rowless.size)))
            // The number the storage line shows is the review list's, read from the catalogue NOW: the user may have confirmed files while this run
            // was walking, and a count taken at the start would put them back. Strays without a row are in the log line only (the list cannot show them).
            UnprovenReview.recordCurrent(applicationContext)
        }
        if (keptUnproven > 0) {
            AppLogger.i(TAG, "Kept $keptUnproven expired device copies whose Drive copy is not proven yet; retried next run")
        }

        // The folders, not just our record of them. A recording the catalog has lost is exactly as old as
        // one it remembers, and the setting promises a daily check of the folder — so a bookkeeping gap
        // must not quietly become an exemption that lasts forever.
        // An untracked device file has no catalogued Drive copy, so in Both/Drive mode nothing proves it reached
        // Drive: it may be the only copy, and it stays (review C7). Device-only mode is unchanged.
        val untrackedDevice = if (keepDevice == null) emptyList()
        else untracked.device.filter { !keepDevice.protects(it.displayName, it.sizeBytes) { gap.timed { keyOfItem(it) } } }
        val deletedDeviceNames = if (target == StorageTarget.LOCAL) {
            deleteExpired(untrackedDevice, localCutoff, "device")
        } else {
            val keptFiles = untrackedDevice.filter { RetentionPolicy.isExpired(it.lastModified, localCutoff) }
            // Untracked files are kept (no catalogued Drive copy to prove); they are not a proof failure, so not in the notice (round 5).
            val kept = keptFiles.size
            if (kept > 0) {
                AppLogger.i(TAG, "Kept $kept expired untracked device file(s): no proven Drive copy in $target mode")
            }
            emptyList()
        }
        val deletedDriveNames = deleteExpired(
            // Row 27: the other folder is asked only about an item old enough to go (a not-yet-expired item is passed on and filtered by age).
            if (keepDrive == null) emptyList() else untracked.drive.filter {
                !RetentionPolicy.isExpired(it.lastModified, driveCutoff) || (
                    !keepDrive.protects(it.displayName, it.sizeBytes) { gap.timed { keyOfItem(it) } } &&
                        !otherFolderKeepsItem(keepDevice, target, it)
                    )
            },
            driveCutoff, "Drive",
        )
        deletedLocal += deletedDeviceNames.size
        deletedDrive += deletedDriveNames.size
        orphanedNames += cascadeForUntracked(untracked, deletedDeviceNames + deletedDriveNames)

        // After the age pass, never before: an expired recording should go because it expired, and
        // counting it against the cap first could evict a newer one that the age rule was going to
        // spare. Running second also means the cap only ever sees what age retention chose to keep.
        val deletedByCap = if (capBytes > 0L && sizesTrusted) sweepStorageCap(capBytes, keptForDrive, orphanedNames, keepDevice, keepDrive, stillThere, onDemand.failed)
        else if (capBytes > 0L) null else 0
        TrashStampGate.skipped(applicationContext, TrashStampGate.Reader.RETENTION, keptForTrashLate)
        gap.timed { RecordingSidecars.deleteOrphanedFor(applicationContext, orphanedNames) }
        val awaitingReconfirm = target != StorageTarget.LOCAL &&
            !RecordingCatalog.areDriveSizesReconfirmed(applicationContext)
        if (awaitingReconfirm) {
            // Sizes were cleared and no Drive sweep has stamped them again yet: everything expired would count as
            // "kept for Drive". Left alone until one has (review C7/N3).
            AppLogger.i(TAG, "No Drive sweep has re-confirmed sizes since they were cleared; the 'kept for Drive' notice waits")
        } else if (!sizesTrusted || deletedByCap == null || !untracked.complete) {
            // A pass did not look, so the count is partial: clearing or lowering the notice now would be a false
            // all-clear. It is left as it was until a run that finishes (N3).
            val which = when {
                !sizesTrusted -> "device-copy age pass"
                deletedByCap == null -> "size cap"
                else -> "untracked-file pass"
            }
            AppLogger.w(TAG, "The $which did not finish this run; the 'kept for Drive' notice is left as it was")
        } else {
            SilentFailureNotifier.updateRetentionWaitingForDrive(applicationContext, keptForDrive.size)
        }

        logKeptByOtherFolder()
        AppLogger.i(
            TAG,
            "Retention sweep complete (deletedLocal=$deletedLocal deletedDrive=$deletedDrive deletedByCap=$deletedByCap)."
        )
        // Always-on: a user who set an age period or a size cap needs to be able to show it ran (review C126).
        RescueLog.usb(
            applicationContext,
            if (deletedByCap == null) {
                SafeLine.of(RescueLines.RETENTION_SWEEP_RAN_CAP_UNKNOWN, Arg.count(deletedLocal), Arg.count(deletedDrive), Arg.count(keptUnproven))
            } else {
                SafeLine.of(RescueLines.RETENTION_SWEEP_RAN, Arg.count(deletedLocal), Arg.count(deletedDrive), Arg.count(deletedByCap), Arg.count(keptUnproven))
            },
        )
        return Result.success()
    }

    /**
     * G16 §5.3, the adaptive step: on a phone where this worker's gap log measured a freeze in the last 30 days, the sweep runs as
     * foreground work (special use) once it has work. Best-effort and always told: a refusal (Android 12+ may refuse from the
     * background) leaves the sweep running as before. Device run 7 decides whether the step stays ([WorkerGapLog.FOREGROUND_STEP_ON]).
     */
    private suspend fun goForegroundIfFrozen(now: Long) {
        if (!WorkerGapLog.foregroundDue(WorkerGapLog.PrefsFreezeStore(applicationContext), "retention", now)) return
        val outcome = com.baba.callvault.utils.runCatchingSuspend {
            setForeground(com.baba.callvault.transcription.HeavyWorkNotification.forCleanUp(applicationContext))
        }
        RescueLog.usb(
            applicationContext,
            SafeLine.of(
                RescueLines.RETENTION_FREEZE,
                Arg.line(
                    outcome.exceptionOrNull()?.let { SafeLine.of(RescueLines.RETENTION_FOREGROUND_REFUSED, Arg.failure(it)) }
                        ?: SafeLine.of(RescueLines.RETENTION_FOREGROUND_ON),
                ),
            ),
        )
    }

    /**
     * Deletes the oldest device copies until the on-device library is back under [capBytes].
     *
     * Device copies only, and only the device copy: a recording that is also in Drive keeps its row,
     * its transcript and its place in the list — the cap frees this phone, it does not destroy the
     * recording. The transcript cascade therefore runs only for the ones whose last copy this takes,
     * which `RecordingCatalog.removeCopyByUri` already handles.
     *
     * @return how many device copies were deleted, or null when the cap sat this run out (see the log).
     */
    private suspend fun sweepStorageCap(
        capBytes: Long, keptForDrive: MutableSet<String>, orphanedNames: MutableCollection<String>, keepDevice: DurableKeep?,
        keepDrive: DurableKeep?,
        stillThere: DriveStillThere,
        proofFailed: Set<String>,
    ): Int? {
        // A keep rule that could not be built must mean "protect everything", not "protect nothing". Sweeping without
        // the exemptions would delete precisely the recordings the user marked to keep, so the cap sits this run
        // out instead and tries again tomorrow.
        if (keepDevice == null) {
            AppLogger.w(TAG, "No keep rule for the device folder; skipping the size cap this run rather than sweeping without the exemption.")
            return null
        }

        val prefs = AppPreferences(applicationContext)
        val target = prefs.getStorageTarget()
        val mergedNames = mergedNames() ?: run {
            AppLogger.w(TAG, "Could not read which recordings are merges; skipping the size cap this run")
            return null
        }
        val entries = RecordingCatalog.allOrNull(applicationContext)
            ?.let { com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(applicationContext, it) { e -> e.displayName } } ?: run {
            AppLogger.w(TAG, "The catalog could not be read; skipping the size cap this run")
            return null
        }
        val uriByName = entries.mapNotNull { e -> e.localUri?.let { e.displayName to it } }.toMap()
        val candidates = entries.mapNotNull { entry ->
            val protectedByMark = gap.timed { keepDevice.protectsEntry(applicationContext, entry, entry.localUri, entry.localSizeBytes) } ||
                // Row 27: every copy with a device URI is asked about the Drive folder, because the cap's candidates are only known after this; the logged count is of copies kept by that folder, not of evictions.
                (entry.localUri != null && gap.timed { otherFolderKeeps(keepDrive, target, entry, entry.localUri, entry.localSizeBytes) })
            StorageCapPolicy.candidateFor(entry, protectedByMark, target, mergedNames)
        }

        keptForDrive += RetentionDriveNotice.keptByCap(candidates, capBytes).filter { it in proofFailed }
        val doomed = StorageCapPolicy.selectForEviction(candidates, capBytes)
        if (doomed.isEmpty()) return 0

        var deleted = 0
        for (name in doomed) {
            gap.tick("cap")
            if (isStopped) {
                AppLogger.w(TAG, "Storage cap was asked to stop after $deleted of ${doomed.size}; the rest waits for the next run")
                break
            }
            val uri = uriByName[name] ?: continue
            // Q36 (b): Both/Drive mode, the Drive copy is confirmed by its URI in this run, else the phone copy stays.
            val entry = entries.firstOrNull { it.displayName == name } ?: continue
            if (target != StorageTarget.LOCAL && !gap.timed { stillThere.confirms(entry) }) continue
            if (gap.timed { lockedDelete(name, uri.toUri()) { RecordingsRepository.deleteCopy(applicationContext, uri.toUri(), orphanedNames) } }) deleted++
        }

        // Said plainly, because it is the one case where the setting visibly does not do what it
        // says: the library stays over the cap and that is the intended answer, not a failure.
        val protectedBytes = StorageCapPolicy.protectedBytes(candidates)
        if (protectedBytes > capBytes) {
            val unproven = candidates.count { it.isOnlyCopy }
            AppLogger.i(
                TAG,
                "Starred, imported and not-yet-in-Drive ($unproven) files alone " +
                    "($protectedBytes bytes) exceed the ${capBytes}-byte cap; staying over it rather than deleting them."
            )
        }
        AppLogger.i(TAG, "Storage cap: deleted $deleted of ${doomed.size} selected device copies.")
        return deleted
    }

    /**
     * Deletes the untracked copies that are past [cutoff], straight through SAF.
     *
     * No catalog bookkeeping, because there is no entry to keep — which also makes this the one part of
     * the sweep that retries itself for free: the folder is re-enumerated every run, so a copy that fails
     * to delete today is simply found again tomorrow.
     */
    /**
     * #539: every automatic delete here runs under the delete lock and re-reads the trash there, so a trash that ran after this run's
     * start snapshot wins (the call is the trash's to empty). Kept for the trash, or with the trash unreadable: false, counted.
     */
    private suspend fun lockedDelete(name: String, uri: android.net.Uri, delete: suspend () -> Boolean): Boolean =
        TrashStampGate.deleteUnlessTrashed(applicationContext, TrashStampGate.Reader.RETENTION, name, uri, delete)
            ?: false.also { keptForTrashLate++ }

    /** Copies left alone because the trash took their call after this run's start (or could not be read at delete time). */
    private var keptForTrashLate = 0

    private suspend fun deleteExpired(items: List<RecordingItem>, cutoff: Long?, where: String): List<RecordingItem> {
        val deleted = mutableListOf<RecordingItem>()
        for (item in items) {
            gap.tick(if (where == "device") "untracked_device" else "untracked_drive")
            if (isStopped) {
                AppLogger.w(TAG, "Untracked $where pass was asked to stop; the rest is found again next run")
                break
            }
            if (!RetentionPolicy.isExpired(item.lastModified, cutoff)) continue
            val gone = gap.timed {
                lockedDelete(item.displayName, item.uri) { runCatchingSuspend { DocumentFile.fromSingleUri(applicationContext, item.uri)?.delete() == true }.getOrDefault(false) }
            }
            if (gone) deleted += item
            else AppLogger.w(TAG, "Could not delete untracked $where copy '${item.displayName}'")
        }
        if (deleted.isNotEmpty()) {
            AppLogger.i(TAG, "Deleted ${deleted.size} untracked $where recording(s) past the retention period")
        }
        return deleted
    }

    /**
     * Takes the transcript, note and summary of every untracked recording this sweep deleted the LAST copy
     * of — the cascade the catalogued half gets for free from [RecordingCatalog], and this half never had.
     *
     * Only names nothing is left of: an untracked copy that survived in the other folder, or a catalog row
     * that still holds a copy, means the recording still exists and its transcript must stay. See
     * [UntrackedCascade] for why that distinction is the whole point.
     */
    private suspend fun cascadeForUntracked(untracked: UntrackedRecordings.Found, deleted: List<RecordingItem>): List<String> {
        if (deleted.isEmpty()) return emptyList()
        // By URI, not by name: a name with a copy in each folder appears twice, and only the copy that was
        // actually deleted may be crossed off. Comparing names here would call a surviving copy deleted.
        val deletedUris = deleted.map { it.uri }.toSet()
        val survivingUntracked = (untracked.device + untracked.drive)
            .filterNot { it.uri in deletedUris }
            .map { it.displayName }
        val cataloguedWithCopies = RecordingCatalog.all(applicationContext)
            .filter { it.localUri != null || it.driveUri != null }
            .map { it.displayName }

        val orphaned = UntrackedCascade.orphanedNames(
            deleted = deleted.map { it.displayName },
            survivingUntracked = survivingUntracked,
            cataloguedWithCopies = cataloguedWithCopies,
        )
        if (orphaned.isEmpty()) return emptyList()
        AppLogger.i(TAG, "Removing what ${orphaned.size} deleted untracked recording(s) left behind")
        TranscriptCascade.deleteFor(applicationContext, orphaned, CascadeReason.RETENTION_DELETE)
        return orphaned.toList()
    }

    /**
     * Row 27: whether the OTHER storage folder's marks keep this copy. Outside device-only mode a star found only in the other
     * folder's sidecar protects the copy here. A folder whose marks could not be built is UNKNOWN, and unknown keeps the copy
     * (never deletes). The file asked about is the one being deleted, so a renamed starred file is found by its content key.
     */
    private fun otherFolderKeeps(other: DurableKeep?, target: StorageTarget, entry: RecordingEntry, uri: String?, size: Long?): Boolean {
        if (target == StorageTarget.LOCAL) return false
        if (other == null) { keptByOtherUnknown++; return true }
        if (other.protectsEntry(applicationContext, entry, uri, size)) { keptByOtherMark++; return true }
        return false
    }

    /** [otherFolderKeeps] for an untracked file (no catalogue entry): by name, size and content key. */
    private fun otherFolderKeepsItem(other: DurableKeep?, target: StorageTarget, item: RecordingItem): Boolean {
        if (target == StorageTarget.LOCAL) return false
        if (other == null) { keptByOtherUnknown++; return true }
        if (other.protects(item.displayName, item.sizeBytes) { gap.timed { keyOfItem(item) } }) { keptByOtherMark++; return true }
        return false
    }

    /** One always-on line per kind, counts only, when a copy was kept this run because of the other folder. */
    private fun logKeptByOtherFolder() {
        if (keptByOtherMark > 0) {
            RescueLog.usb(applicationContext, SafeLine.of(RescueLines.RETENTION_KEPT_OTHER_FOLDER_MARK, Arg.count(keptByOtherMark)))
        }
        if (keptByOtherUnknown > 0) {
            RescueLog.usb(applicationContext, SafeLine.of(RescueLines.RETENTION_KEPT_OTHER_FOLDER_UNKNOWN, Arg.count(keptByOtherUnknown)))
        }
    }

    /** Whether [keep] protects this copy; a folder with no keep rule protects everything in it (nothing is deleted there). */
    private fun isKept(keep: DurableKeep?, entry: RecordingEntry, uri: String?, size: Long?): Boolean =
        keep == null || keep.protectsEntry(applicationContext, entry, uri, size)

    /** The content key of an untracked file, read only when a keep rule needs it; null when it cannot be read (then it is kept). */
    private fun keyOfItem(item: RecordingItem): String? =
        FileFingerprint.of(applicationContext, item.uri, item.sizeBytes, 0L)?.contentKey()

    /** Names of merge outputs, or null when they cannot be read (the caller then deletes nothing). */
    private suspend fun mergedNames(): Set<String>? = runCatching {
        RecordingDatabase.get(applicationContext).mergePartDao().allMergedNames().toSet()
    }.getOrElse {
        AppLogger.w(TAG, "Reading the merge outputs failed: ${it.message}")
        null
    }

    companion object {
        private const val TAG = "CV:RetentionSweep"
    }
}
