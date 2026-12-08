/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The recorder's answer to "who else is recording" (BabApps #410), 6 s into a carrier call (BabApps #545 S2-H6).
 *
 * It used to run `dumpsys audio` on every carrier call: a full audio-service dump under its lock. The recorder (shell uid, MODIFY_AUDIO_ROUTING)
 * already reads the live recording list in process ([VoipCallCandidatesReads.otherAppCaptures]), un-anonymised, so the dump is needed only when that
 * list cannot settle the question:
 *  - the list was not read, or any uid in it is anonymised (-1): this reader cannot see others, so the dump answers;
 *  - another app is recording on a source that is not a call source: the old rule names it only if it STARTED inside the call, and a live
 *    list carries no start time, so the dump decides;
 *  - a uid whose package is unknown or ambiguous (shared uid) cannot be named, so the dump decides.
 *
 * Everything else is answered here, in the same event-line shape [com.baba.callvault.services.recording.RecordingClients] parses: another app
 * HOLDING a call source is named (the old rule's second branch), a hotword detector and our own app never are, and an empty list names nobody.
 * Known difference, said plainly: an app that started and STOPPED recording before this read is no longer seen on this path (the dump's event
 * history would have named it); only a capture that is still held can have taken the call stream from ours.
 */
internal object OtherRecordersLive {

    const val DUMP_KEY = "audio_recording_clients"

    /** First line of a live answer; the parser ignores it. The app reads it to log which mode answered (the dump never starts with it). */
    const val LIVE_MARKER = "# live recording list"

    /** How long the live recording list may take; past it the dump answers. */
    private const val LIVE_CAP_MS = 1_500L

    private const val FIRST_APPLICATION_UID = 10_000
    private val CALL_SOURCES = mapOf(2 to "VOICE_UPLINK", 3 to "VOICE_DOWNLINK", 4 to "VOICE_CALL")

    /** The real read: the live list through [VoipCallCandidatesReads.otherAppCaptures], the dump through [fallback]. */
    fun read(packagesForUid: (Int) -> Array<String>?, fallback: () -> String?): String? =
        answer(VoipCallCandidatesReads.otherAppCaptures(LIVE_CAP_MS), com.baba.callvault.BuildConfig.APPLICATION_ID, packagesForUid, fallback)

    /** [captures] the live list (null = not read); [fallback] runs the dump, called at most once and only when this cannot settle it. */
    fun answer(
        captures: List<VoipCallCandidates.RawCap>?,
        ownPackage: String,
        packagesForUid: (Int) -> Array<String>?,
        fallback: () -> String?,
    ): String? {
        if (captures == null || captures.any { it.uid < 0 }) return fallback()
        val lines = ArrayList<String>()
        var riid = 0
        for (c in captures) {
            if (c.uid < FIRST_APPLICATION_UID || c.source == VoipCallCandidates.SOURCE_HOTWORD) continue
            val packages = runCatching { packagesForUid(c.uid) }.getOrNull()
            if (packages == null || packages.size != 1) return fallback()
            if (packages[0] == ownPackage) continue
            val name = CALL_SOURCES[c.source] ?: return fallback()
            lines += "rec update riid:${++riid} uid:${c.uid} session:0 src:$name not silenced pack:${packages[0]}"
        }
        return (listOf(LIVE_MARKER) + lines).joinToString("\n")
    }
}
