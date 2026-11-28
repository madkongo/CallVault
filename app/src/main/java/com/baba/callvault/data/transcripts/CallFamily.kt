/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.userdata.SafSidecarFolderIo
import com.baba.callvault.system.interop.BcrMetadata
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Which channel layout a recording has (G10 §6.4, #320). App-call capture puts the user on channel A by construction; carrier
 * capture's order is an OEM detail that is learned ([SpeakerTurnsRepository.trustedMap]). One app-wide map named the wrong
 * speaker in an app call on a phone whose carrier layout is the other way round.
 *
 * | Recording | Family |
 * |---|---|
 * | an app-call name (not a carrier call, not imported) | [Family.APP] |
 * | a carrier name whose details file marks an app-call mix (`callvault.app_call_mix`, Samsung Wi-Fi Calling, #45) | [Family.APP] |
 * | a carrier name, any other (its details file without the marker: older mix recordings stay carrier; Swap corrects them) | [Family.CARRIER] |
 * | imported | [Family.CARRIER] |
 * | the details file unreadable or absent | [Family.CARRIER]; debug line |
 */
object CallFamily {

    private const val TAG = "CV:CallFamily"

    enum class Family { APP, CARRIER }

    /** Test seam: whether [name]'s details file marks an app-call mix; null = absent or unreadable. */
    @VisibleForTesting
    internal var mixMarker: suspend (Context, String) -> Boolean? = ::readMixMarker

    @VisibleForTesting
    internal fun resetForTest() { mixMarker = ::readMixMarker }

    suspend fun of(context: Context, displayName: String): Family {
        if (ImportedRecording.isImported(displayName)) return Family.CARRIER
        if (!RecordingsRepository.isCarrierCall(displayName)) return Family.APP
        return when (mixMarker(context, displayName)) {
            true -> Family.APP
            false -> Family.CARRIER
            null -> Family.CARRIER.also { AppLogger.i(TAG, "No readable details file; the carrier layout is assumed") }
        }
    }

    /**
     * One folder listing and one small read, off the main thread; only for a carrier name. Read per display (the transcript
     * opened, a summary, a share), never per row of a list.
     */
    private suspend fun readMixMarker(context: Context, displayName: String): Boolean? = withContext(Dispatchers.IO) {
        runCatchingSuspend {
            val folder = AppPreferences(context).getRecordingFolderUri() ?: return@runCatchingSuspend null
            val io = SafSidecarFolderIo(context)
            val listing = io.list(folder) ?: return@runCatchingSuspend null
            val index = listing.names.indexOf(MetadataSidecar.sidecarNameFor(displayName)).takeIf { it >= 0 }
                ?: return@runCatchingSuspend null
            val text = io.read(listing.uris[index]) ?: return@runCatchingSuspend null
            BcrMetadata.appCallMixOf(text)
        }.onFailure { AppLogger.i(TAG, "The details file could not be read: ${it.javaClass.simpleName}") }.getOrNull()
    }
}
