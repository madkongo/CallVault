/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Deletes the sidecars CallVault writes beside a recording (the `.md` transcript/notes and the `.json` details) from
 * the device folder and the Drive folder, the way [RecordingsRepository.deleteRecording] does for an ordinary delete.
 *
 * For the recordings whose audio goes by another path: a part retired by a merge, and the hidden parts of a merged
 * call deleted for good (owner decision N2). One listing per folder for the whole set. Every failure is logged;
 * never throws.
 */
object RecordingSidecars {

    private const val TAG = "CV:Sidecars"

    /**
     * Which sidecars of [fromAudio] to rename to follow it to [toAudio], given one folder's names (C100). A sidecar goes
     * only when the one it would become does not exist yet, and not when another audio file of the old base is left
     * (it shares the sidecar). Pure.
     */
    internal fun renamePlan(folderNames: Collection<String>, fromAudio: String, toAudio: String): Map<String, String> {
        val present = folderNames.toHashSet()
        val oldBase = fromAudio.substringBeforeLast('.', fromAudio)
        val shared = folderNames.any { it != fromAudio && RecordingsRepository.isAudioName(it) && it.substringBeforeLast('.', it) == oldBase }
        if (shared) return emptyMap()
        return listOf(
            TranscriptSidecar.sidecarNameFor(fromAudio) to TranscriptSidecar.sidecarNameFor(toAudio),
            MetadataSidecar.sidecarNameFor(fromAudio) to MetadataSidecar.sidecarNameFor(toAudio),
        ).filter { (old, new) -> old in present && new !in present }.toMap()
    }

    /**
     * Which sidecars of [fromAudio] to COPY to [toAudio] in one folder, given its names (G02-E2, design §5c step 5): the `.md` and the
     * `.json` that exist and whose target does not exist yet (the same rule as [renamePlan]), so a resumed copy never overwrites what
     * the first one, or anything else, already wrote. Pure.
     */
    internal fun copyPlan(folderNames: Collection<String>, fromAudio: String, toAudio: String): Map<String, String> {
        val present = folderNames.toHashSet()
        return listOf(
            TranscriptSidecar.sidecarNameFor(fromAudio) to TranscriptSidecar.sidecarNameFor(toAudio),
            MetadataSidecar.sidecarNameFor(fromAudio) to MetadataSidecar.sidecarNameFor(toAudio),
        ).filter { (old, new) -> old in present && new !in present }.toMap()
    }

    /**
     * Copies the sidecars of [fromAudio] to [toAudio] in the device and the Drive folder (G02-E2, design §5c step 5): nothing is moved
     * or deleted, and the original keeps its own. The copied `.json` keeps every key but loses the original's `superseded_by` and
     * content key ([UserBlockFormat.forCopy]): it describes other bytes now, and the repaired copy must never inherit the mark.
     * True only when every configured folder was listed and every planned copy was written; false means "try again later", never
     * "nothing to copy". Never throws.
     */
    suspend fun copyFor(
        context: Context, fromAudio: String, toAudio: String,
        io: com.baba.callvault.data.userdata.SidecarFolderIo = com.baba.callvault.data.userdata.UserSidecar.ioFactory(context),
    ): Boolean = withContext(Dispatchers.IO) {
        val prefs = AppPreferences(context)
        var ok = true
        for (folder in listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())) {
            val listing = runCatchingSuspend { io.list(folder) }.getOrNull()
            if (listing == null) { ok = false; continue }
            copyPlan(listing.names, fromAudio, toAudio).forEach { (old, new) ->
                val uri = listing.uris[listing.names.indexOf(old)]
                val text = runCatchingSuspend { io.read(uri) }.getOrNull()
                if (text == null) { ok = false; return@forEach }
                val body = if (new.endsWith(".json", ignoreCase = true)) com.baba.callvault.data.userdata.UserBlockFormat.forCopy(text) else text
                // A transcript `.md` under a new name is marked BEFORE it exists (r3), or a setting-off delete would skip it.
                if (TranscriptSidecar.isSidecarName(new) && !com.baba.callvault.system.interop.SidecarMarks.markMayExist(context, new)) { ok = false; return@forEach }
                if (runCatchingSuspend { io.put(folder, new, null, body) }.getOrNull() == null) ok = false
            }
        }
        if (!ok) AppLogger.w(TAG, "Some sidecars of a repaired recording could not be copied yet")
        ok
    }

    /** Renames the sidecars of a renamed recording in the device folder; returns how many. Never throws. */
    suspend fun renameFor(context: Context, fromAudio: String, toAudio: String): Int = withContext(Dispatchers.IO) {
        // Both folders: a Both-mode call renamed in the device folder has its Drive copy renamed with it, and the Drive `.json` follows
        // (renamePlan leaves a folder alone while an audio file of the old name is still in it, so a Drive copy that could not be
        // renamed keeps its sidecar).
        val prefs = AppPreferences(context)
        listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri()).sumOf { folder -> renameIn(context, folder, fromAudio, toAudio) }
    }

    private fun renameIn(context: Context, folder: android.net.Uri, fromAudio: String, toAudio: String): Int {
        return runCatching {
            val listing = SafHelper.listChildren(context, folder) ?: return@runCatching 0
            var renamed = 0
            renamePlan(listing.names, fromAudio, toAudio).forEach { (old, new) ->
                val uri = listing.uris[listing.names.indexOf(old)]
                // A transcript `.md` under a new name is marked BEFORE the rename (r3); without the mark it stays under its old
                // name and the next rescan tries again.
                if (TranscriptSidecar.isSidecarName(new) && !com.baba.callvault.system.interop.SidecarMarks.markMayExist(context, new)) return@forEach
                // renameDocument answers null when the provider refused (it hands back the same URI when the document kept it).
                val ok = runCatching { android.provider.DocumentsContract.renameDocument(context.contentResolver, uri, new) }.getOrNull() != null
                if (ok) renamed++ else com.baba.callvault.system.storage.DriveCopyJournal.record(context, SafeLine.of(LibraryLines.RENAME_RELINK_SIDECAR_NOT_RENAMED))
            }
            renamed
        }.getOrElse { AppLogger.w(TAG, "Could not rename sidecars: ${it.message}"); 0 }
    }

    /** Deletes the sidecars of [audioNames] in both folders; returns how many were deleted. */
    suspend fun deleteFor(context: Context, audioNames: Collection<String>): Int = withContext(Dispatchers.IO) {
        if (audioNames.isEmpty()) return@withContext 0
        val wanted = audioNames.flatMapTo(HashSet()) {
            listOf(TranscriptSidecar.sidecarNameFor(it), MetadataSidecar.sidecarNameFor(it))
        }
        val prefs = AppPreferences(context)
        var deleted = 0
        for (folder in listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())) {
            runCatching {
                val tree = DocumentFile.fromTreeUri(context, folder) ?: run {
                    AppLogger.w(TAG, "Could not open $folder to delete ${wanted.size} sidecar(s)")
                    return@runCatching
                }
                for (doc in tree.listFiles()) {
                    val name = doc.name ?: continue
                    if (com.baba.callvault.system.storage.RecordingNames.isNeverARecording(name)) continue // hidden or staging: never a sidecar of ours
                    if (!doc.isFile || name !in wanted) continue
                    val gone = runCatching { doc.delete() }.getOrElse { e ->
                        AppLogger.w(TAG, "Deleting sidecar '$name' threw: ${e.message}")
                        false
                    }
                    if (gone) deleted++ else AppLogger.w(TAG, "Sidecar '$name' in $folder was not deleted; it stays")
                }
            }.onFailure { AppLogger.w(TAG, "Could not list $folder to delete sidecars: ${it.message}") }
        }
        deleted
    }

    /**
     * Every name a delete of [audioNames] removes from a folder: the audio, the `.md` transcript/notes sidecar and the
     * `.json` details file beside it (C41: the bulk delete used to leave the `.json`, which holds the number and the
     * contact name). Pure.
     */
    internal fun namesToDelete(audioNames: Collection<String>): Set<String> =
        audioNames.flatMapTo(HashSet()) {
            listOf(it, TranscriptSidecar.sidecarNameFor(it), MetadataSidecar.sidecarNameFor(it))
        }

    /**
     * The sidecars in one folder, given its [folderNames], that go with [orphanedAudio] (recordings whose last copy
     * was just deleted). Pure.
     *
     * A sidecar is named by its audio's base name, so two audio files of one base (`call.ogg`, `call.m4a`) share it.
     * It is therefore planned only when NO audio file with that base is left in this folder: a copy that survived
     * (a failed delete, a file the catalog never knew, a Drive listing still showing it) keeps its text. Only
     * sidecar names derived from [orphanedAudio] are ever returned, so nothing else in a shared folder is touched.
     */
    internal fun orphanedSidecarsIn(folderNames: Collection<String>, orphanedAudio: Collection<String>): Set<String> {
        if (orphanedAudio.isEmpty()) return emptySet()
        val audioBases = folderNames.filter { RecordingsRepository.isAudioName(it) }
            .mapTo(HashSet()) { it.substringBeforeLast('.', it) }
        val present = folderNames.toHashSet()
        return orphanedAudio
            .filter { it.substringBeforeLast('.', it) !in audioBases }
            .flatMap { listOf(TranscriptSidecar.sidecarNameFor(it), MetadataSidecar.sidecarNameFor(it)) }
            .filterTo(HashSet()) { it in present && !RecordingsRepository.isAudioName(it) }
    }

    /**
     * The sidecars of [finished] recordings (every copy gone), deleted using folder listings the caller ALREADY holds, so a batch
     * delete lists each folder once, not once for the audio and again for the sidecars (N2-121, BabApps #431). Each listing was
     * taken before the audio went, so the [finished] audio names are taken out of it first; a sidecar goes only when no audio of
     * its base is left in that folder ([orphanedSidecarsIn]). Never throws; returns how many were deleted.
     */
    suspend fun deleteOrphanedIn(
        context: Context, listings: List<com.baba.callvault.system.storage.DriveCopyProtocol.Listing>, finished: Collection<String>,
    ): Int = withContext(Dispatchers.IO) {
        if (finished.isEmpty()) return@withContext 0
        val gone = finished.toHashSet()
        var deleted = 0
        for (listing in listings) {
            runCatchingSuspend {
                val remaining = listing.names.filter { it !in gone }
                val doomed = orphanedSidecarsIn(remaining, finished)
                listing.names.forEachIndexed { i, name ->
                    if (name !in doomed) return@forEachIndexed
                    val ok = runCatchingSuspend { DocumentFile.fromSingleUri(context, listing.uris[i])?.takeIf { it.isFile }?.delete() == true }
                        .getOrElse { e -> AppLogger.w(TAG, "Deleting a sidecar threw: ${e.javaClass.simpleName}"); false }
                    if (ok) deleted++ else AppLogger.w(TAG, "A sidecar was not deleted; it stays")
                }
            }.onFailure { AppLogger.w(TAG, "Could not clean up sidecars from a folder listing: ${it.javaClass.simpleName}") }
        }
        deleted
    }

    /**
     * Deletes the sidecars of recordings whose LAST copy has just been deleted (C41), from the device and Drive folders.
     * One listing per folder for the whole set, and a sidecar goes only when no audio of its base is left in that
     * folder ([orphanedSidecarsIn]). A folder that cannot be listed is skipped and logged; the sidecars stay. Never throws.
     */
    suspend fun deleteOrphanedFor(context: Context, orphanedAudio: Collection<String>): Int = withContext(Dispatchers.IO) {
        if (orphanedAudio.isEmpty()) return@withContext 0
        val prefs = AppPreferences(context)
        var deleted = 0
        for (folder in listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())) {
            runCatching {
                val listing = SafHelper.listChildren(context, folder) ?: run {
                    AppLogger.w(TAG, "Could not list a storage folder; the sidecars of ${orphanedAudio.size} deleted recording(s) stay there")
                    return@runCatching
                }
                val doomed = orphanedSidecarsIn(listing.names, orphanedAudio)
                listing.names.forEachIndexed { i, name ->
                    if (name !in doomed) return@forEachIndexed
                    val gone = runCatching {
                        val doc = DocumentFile.fromSingleUri(context, listing.uris[i])
                        // Only a plain file: a folder that happens to carry a sidecar's name is never touched.
                        if (doc == null || !doc.isFile) {
                            AppLogger.w(TAG, "'$name' is not a plain file; left alone")
                            return@runCatching false
                        }
                        doc.delete()
                    }.getOrElse { e -> AppLogger.w(TAG, "Deleting sidecar '$name' threw: ${e.message}"); false }
                    if (gone) deleted++ else AppLogger.w(TAG, "Sidecar '$name' was not deleted; it stays")
                }
            }.onFailure { AppLogger.w(TAG, "Could not clean up sidecars in a storage folder: ${it.message}") }
        }
        if (deleted > 0) AppLogger.i(TAG, "Deleted $deleted sidecar(s) of ${orphanedAudio.size} recording(s) whose last copy went")
        deleted
    }
}
