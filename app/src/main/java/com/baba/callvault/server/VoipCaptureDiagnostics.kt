/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.media.AudioRecord

/** Read-only account of the audio stack for an app call's log, moved out of [VoipCaptureSession] (BabApps #522, file-size ratchet). */
internal object VoipCaptureDiagnostics {
    /** Cap on each vendor audio list in the log; the value is for reading, not for completeness. */
    private const val VENDOR_LIST_MAX_CHARS = 300

    /**
     * The allow-lists vivo's audioserver consults before zero-filling a remote-submix record during a call (keys found
     * in its binary, 2026-09-28), read with getParameters — read-only; nothing here sets anything. Empty on other
     * ROMs, which do not answer these keys.
     */
    fun vendorAudioLists(): String = runCatching {
        val get = A11yUidAccessReal.audioSystemClass().getMethod("getParameters", String::class.java)
        listOf("LiveAppList", "RemoteProtectList", "RemoteSubmixSupp", "APPShare").joinToString(" ") { key ->
            "$key=[${(get.invoke(null, key) as String?).orEmpty().take(VENDOR_LIST_MAX_CHARS)}]"
        }
    }.getOrElse { "unavailable (${it.javaClass.simpleName})" }

    /** The device [record] is routed to, for the guard's route line (BabApps #523); null when there is no record, no route yet, or the read threw. */
    fun routeOf(record: AudioRecord?): NearGuard.NearRoute? = runCatching { record?.routedDevice?.let { NearGuard.NearRoute(it.type, it.address) } }.getOrNull()

    /** Android's own account of a record: silenced or not, routed device, source, session. Diagnostics only. */
    fun recordStatus(record: AudioRecord?): String = runCatching {
        if (record == null) return@runCatching "none"
        val cfg = record.activeRecordingConfiguration
        val dev = record.routedDevice
        "silenced=${cfg?.isClientSilenced} routed=${dev?.type}:${dev?.address} source=${cfg?.clientAudioSource} " +
            "session=${record.audioSessionId} state=${record.recordingState}"
    }.getOrElse { "unavailable (${it.javaClass.simpleName})" }
}
