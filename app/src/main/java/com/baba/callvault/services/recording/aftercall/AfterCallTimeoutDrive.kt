/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AuthoredName
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * Whether a TIMEOUT delete may take the Drive copy too (BabApps #548, design section 6.4, review R3-H1 and S9).
 *
 * A call nobody decided on must not lose a Drive file that is not provably the one this phone uploaded during the wait. The rule:
 * the Drive audio, and its `.json` sidecar if there is one, must still be at the URI with the size and modified time this phone
 * recorded when its own upload finished ([AfterCallDecisions.Held.uploadedAudio] / `uploadedSidecar`). Anything different, missing or
 * unreadable keeps the Drive copy; only the phone copy goes. The deleted URIs are exactly those, never a name.
 *
 * S9: a CallVault-named audio file in the folder that this phone did not write, and that is newer than the question (or whose time
 * cannot be read), means another phone may be recording into the same folder: the Drive copy stays. "This phone wrote it" is read
 * from the catalog (a row whose origin is one of the five own writers), never from the own-publish ledger, which holds only
 * failed catalog writes: this phone's own next call is a catalog row and must not trip it.
 */
internal object AfterCallTimeoutDrive {

    /** One file of the Drive folder as the provider lists it now. */
    data class Listed(val name: String, val uri: String, val size: Long, val mtime: Long)

    /** Why the Drive copy is kept: one fixed word each, for the always-on line. */
    enum class KeepReason { NO_UPLOAD_ID, UNREADABLE, CHANGED, OTHER_FILE, SIDECAR_MISSING, OTHER_PHONE }

    sealed interface Verdict {
        /** Delete exactly these Drive documents (the audio, and the sidecar when there is one). */
        data class Delete(val uris: List<Uri>) : Verdict

        /** Keep the Drive copy; [reason] is a fixed word for the always-on line. */
        data class Keep(val reason: KeepReason) : Verdict
    }

    private val AUDIO_EXTENSIONS = setOf("ogg", "opus", "m4a", "mp4", "aac", "mp3", "wav", "flac", "3gp", "amr")

    /**
     * The pure decision. [listing] null = the Drive folder could not be read. [isOwnCatalogued] says whether this phone's catalog holds
     * a row of that name with a proven own origin (RECORDED, MERGED, RESCUED, WAITING, REPAIRED); null = the catalog is unreadable.
     * [isCallVaultName] says whether a name is one CallVault writes.
     */
    fun decide(
        held: AfterCallDecisions.Held,
        listing: List<Listed>?,
        isOwnCatalogued: (String) -> Boolean?,
        isCallVaultName: (String) -> Boolean,
    ): Verdict {
        val audioId = held.uploadedAudio ?: return Verdict.Keep(KeepReason.NO_UPLOAD_ID)
        if (listing == null) return Verdict.Keep(KeepReason.UNREADABLE)
        // The document by identity, not by URI text (a listing and the copier name the same file differently), and still under its name.
        val audio = listing.firstOrNull { sameDocument(it.uri, audioId.uri) }
        if (audio == null || audio.name != held.displayName || audio.size != audioId.size || audio.mtime != audioId.mtime) return Verdict.Keep(KeepReason.CHANGED)
        val base = held.displayName.substringBeforeLast('.')
        val sidecarName = MetadataSidecar.sidecarNameFor(held.displayName)
        val siblings = listing.filter { !sameDocument(it.uri, audio.uri) && it.name.substringBeforeLast('.') == base }
        val sidecars = siblings.filter { it.name == sidecarName }
        if (siblings.any { it.name != sidecarName }) return Verdict.Keep(KeepReason.OTHER_FILE)
        val sidecarId = held.uploadedSidecar
        val sidecarDocs = sidecars.takeIf { it.isNotEmpty() }
        if (sidecarDocs != null && sidecarId == null) return Verdict.Keep(KeepReason.SIDECAR_MISSING)
        if (sidecarId != null) {
            val doc = sidecarDocs?.singleOrNull { sameDocument(it.uri, sidecarId.uri) }
            if (doc == null || sidecarDocs.size != 1 || doc.size != sidecarId.size || doc.mtime != sidecarId.mtime) return Verdict.Keep(KeepReason.CHANGED)
        }
        // S9: a CallVault-named audio this phone did not write, newer than the question or of unknown age, may be another phone's call.
        val fresh = listing.filter {
            !sameDocument(it.uri, audio.uri) && isAudioName(it.name) && (it.mtime < 0L || it.mtime > held.askedAt) && it.name.substringBeforeLast('.') != base
        }
        for (file in fresh) {
            if (!isCallVaultName(file.name)) continue
            when (isOwnCatalogued(file.name)) {
                null -> return Verdict.Keep(KeepReason.UNREADABLE)
                false -> return Verdict.Keep(KeepReason.OTHER_PHONE)
                true -> Unit
            }
        }
        return Verdict.Delete(listOfNotNull(audioId.uri, sidecarId?.uri).map(Uri::parse))
    }

    private fun sameDocument(a: String, b: String) = RecordingDeleter.keyOf(Uri.parse(a)) == RecordingDeleter.keyOf(Uri.parse(b))

    private fun isAudioName(name: String) = name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

    /** Reads the Drive folder and the ledger, decides, and writes the always-on line. Any failure along the way is a Keep. */
    suspend fun verdict(context: Context, held: AfterCallDecisions.Held): Verdict {
        val prefs = AppPreferences(context)
        val listing = runCatchingSuspend {
            val folder = prefs.getDriveFolderUri()
            if (folder == null) null else lister(context, folder)
        }.getOrNull()
        val origins = RecordingCatalog.allOrNull(context)?.associate { it.displayName to it.origin }
        val template = prefs.getFileNameTemplate()
        val verdict = runCatchingSuspend {
            decide(
                held, listing,
                isOwnCatalogued = { name -> origins?.let { it[name]?.isOwnWriter == true } },
                isCallVaultName = { AuthoredName.isCallVaultName(it, template) },
            )
        }.getOrElse { Verdict.Keep(KeepReason.UNREADABLE) }
        if (verdict is Verdict.Keep) {
            val line: SafeLine = SafeLine.of(CallLines.AFTERCALL_TIMEOUT_DRIVE_KEPT, Arg.recording(held.displayName), Arg.code(verdict.reason))
            CallEndLog.record(context, line)
            DriveCopyJournal.record(context, line)
        }
        return verdict
    }

    /** Lists the Drive folder. A seam so a test can answer for a provider. Null = unreadable. */
    @androidx.annotation.VisibleForTesting
    internal var lister: (Context, Uri) -> List<Listed>? = { context, folder ->
        SafHelper.listChildren(context, folder)?.let { l ->
            l.names.indices.map { i -> Listed(l.names[i], l.uris[i].toString(), l.sizes.getOrElse(i) { -1L }, l.lastModified.getOrElse(i) { -1L }) }
        }
    }
}
