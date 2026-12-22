/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import android.net.Uri
import androidx.annotation.VisibleForTesting
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.userdata.SafSidecarFolderIo
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.system.interop.BcrMetadata
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.transcription.RenameForwarding
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.runCatchingSuspend
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which channel layout a recording has (G10 §6.4, #320). App-call capture puts the user on channel A by construction; carrier
 * capture's order is an OEM detail that is learned ([SpeakerTurnsRepository.trustedMap]). One app-wide map named the wrong
 * speaker in an app call on a phone whose carrier layout is the other way round.
 *
 * | Recording | Family |
 * |---|---|
 * | imported | [Family.CARRIER] |
 * | an app-call name (not a carrier call) | [Family.APP] |
 * | a carrier name with a local mark ([CallFamilyMarks], written at call end where the near channel is decided) | the mark: [Family.APP] for an app-call mix (Samsung Wi-Fi Calling, #45), else [Family.CARRIER] |
 * | a carrier name with no mark, details files off | [Family.CARRIER] (no file can say otherwise; no listing) |
 * | no mark, details files on: the details file's `callvault.app_call_mix` | true → APP; false or no marker → CARRIER |
 * | no mark, and the details file cannot be read within [SIDECAR_TIMEOUT_MS] | [Family.UNKNOWN]: neutral labels, never a guess that is then stored in a summary |
 *
 * Bounded (review G10-D r1): the mark is an O(1) prefs read; the details-file fallback lists the folder at most ONCE per
 * [Resolver] (a share or save batch uses one), each listing and read bounded by [SIDECAR_TIMEOUT_MS]; a decided answer is
 * cached per name for the process (a recording's family is fixed at capture).
 */
object CallFamily {

    private const val TAG = "CV:CallFamily"

    /** The bound of one details-file listing or read (review G10-D r1). */
    const val SIDECAR_TIMEOUT_MS = 1_500L

    /** Decided answers kept per process; cleared whole when it grows past this, so it can never grow without bound. */
    private const val CACHE_MAX = 512

    enum class Family { APP, CARRIER, UNKNOWN }

    private val cache = ConcurrentHashMap<String, Family>()

    /** Test seams: the folder listing and the file read the details-file fallback does. */
    @VisibleForTesting
    internal var listFolder: (Context, Uri) -> DriveCopyProtocol.Listing? = { c, f -> SafSidecarFolderIo(c).list(f) }

    @VisibleForTesting
    internal var readFile: (Context, Uri) -> String? = { c, u -> SafSidecarFolderIo(c).read(u) }

    @VisibleForTesting
    internal fun resetForTest() {
        listFolder = { c, f -> SafSidecarFolderIo(c).list(f) }
        readFile = { c, u -> SafSidecarFolderIo(c).read(u) }
        cache.clear()
    }

    /** One recording's family. A batch (a share, a save of several calls) uses one [Resolver] instead. */
    suspend fun of(context: Context, displayName: String): Family = Resolver(context).of(displayName)

    /** Resolves many names with at most one folder listing between them. Not thread-safe: one batch, one coroutine. */
    class Resolver(context: Context) {
        private val context = context.applicationContext
        private var listed = false
        private var listing: DriveCopyProtocol.Listing? = null

        suspend fun of(displayName: String): Family {
            if (ImportedRecording.isImported(displayName)) return Family.CARRIER
            if (!RecordingsRepository.isCarrierCall(displayName)) return Family.APP
            cache[displayName]?.let { return it }
            // Off the main thread: the first read loads the marks file, and the forwarding read walks its entries (review G10-D r2).
            val mark = withContext(Dispatchers.IO) { CallFamilyMarks.read(context, displayName) }
            val decided = mark?.let { if (it) Family.APP else Family.CARRIER }
                ?: fromDetailsFile(displayName)
            // #560 D3b: an app's word in a name with no app-call mark is never taken for a phone call: nothing is learned from it.
            if (mark == null && decided == Family.CARRIER && AppCallNames.looksLikeAppCall(displayName)) return unknown("app_label_no_mark")
            if (decided != Family.UNKNOWN) remember(displayName, decided)
            return decided
        }

        private suspend fun fromDetailsFile(displayName: String): Family {
            val prefs = AppPreferences(context)
            // With details files off there is no file to read: a listing would only confirm "carrier" (review G10-D r1).
            if (!prefs.isWriteMetadataFileEnabled()) return Family.CARRIER
            val folder = prefs.getRecordingFolderUri() ?: return Family.CARRIER
            val files = listOnce(folder) ?: return unknown("the folder could not be listed in time")
            val index = files.names.indexOf(MetadataSidecar.sidecarNameFor(displayName)).takeIf { it >= 0 }
                ?: return Family.CARRIER
            val text = bounded { readFile(context, files.uris[index]) } ?: return unknown("the details file could not be read in time")
            return when (BcrMetadata.appCallMixOf(text)) {
                true -> Family.APP
                false -> Family.CARRIER
                null -> unknown("the details file does not parse")
            }
        }

        private suspend fun listOnce(folder: Uri): DriveCopyProtocol.Listing? {
            if (!listed) {
                listed = true
                listing = bounded { listFolder(context, folder) }
            }
            return listing
        }

        private fun unknown(why: String): Family {
            AppLogger.i(TAG, "Call family unknown: $why; neutral speaker labels")
            return Family.UNKNOWN
        }

        /** A provider call bounded by [SIDECAR_TIMEOUT_MS]; the blocked thread is interrupted on timeout. Null = no answer. */
        private suspend fun <T : Any> bounded(read: () -> T?): T? = runCatchingSuspend {
            withTimeoutOrNull(SIDECAR_TIMEOUT_MS) { runInterruptible(Dispatchers.IO) { read() } }
        }.getOrNull()
    }

    private fun remember(displayName: String, family: Family) {
        if (cache.size >= CACHE_MAX) cache.clear()
        cache[displayName] = family
    }
}

/**
 * The local call-family mark (review G10-D r1, #320, #45): written at call end where the near channel is decided, for every
 * carrier-named recording, so display, share and save never need the details file (which is off by default). Read under
 * the name and every older name forwarding to it (a rename since the call).
 */
@DurablePrefs(offMain = "written by the call-end steps (RecordingForegroundService.writeMetadataSidecar, WaitingCallSteps.writeDetails), both suspend and off the main thread")
object CallFamilyMarks {

    private const val FILE = "cv_call_family"
    private const val APP_CALL_MIX = "mix"
    private const val CARRIER = "carrier"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Marks [displayName]: an app-call mix under a carrier name, or a carrier capture. Committed; never throws. */
    fun record(context: Context, displayName: String, appCallMix: Boolean) {
        runCatching { prefs(context).edit().putString(displayName, if (appCallMix) APP_CALL_MIX else CARRIER).commit() }
            .onFailure { AppLogger.w("CV:CallFamily", "Could not keep the call-family mark: ${it.javaClass.simpleName}") }
    }

    /** True for an app-call mix, false for a carrier capture, null when no mark is kept (or it cannot be read). */
    fun read(context: Context, displayName: String): Boolean? = runCatching {
        val p = prefs(context)
        val names = listOf(displayName) + (RenameForwarding.withNamesForwardingTo(context, listOf(displayName)) - displayName)
        names.firstNotNullOfOrNull { p.getString(it, null) }?.let { it == APP_CALL_MIX }
    }.getOrNull()

    @VisibleForTesting
    internal fun clearForTest(context: Context) { prefs(context).edit().clear().commit() }
}
