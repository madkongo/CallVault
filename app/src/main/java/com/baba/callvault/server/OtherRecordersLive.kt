/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * The recorder's answer to "who else is recording" (BabApps #410), 6 s into a carrier call (BabApps #545 S2-H6).
 *
 * It used to run `dumpsys audio` on every carrier call: a full audio-service dump under its lock. The recorder (shell uid, MODIFY_AUDIO_ROUTING)
 * already reads the live recording list in process ([VoipCallCandidatesReads.otherAppCaptures]), un-anonymised, so the dump is needed only when that
 * list cannot settle the question. Every such fallback is told to the app as a [OtherRecordersWhy] on the first line of the answer, so the always-on log says WHY.
 *
 * Everything the list can settle is answered here, in the event-line shape [com.baba.callvault.services.recording.RecordingClients] parses: another app
 * HOLDING a call source is named (the old rule's second branch; a silenced capture keeps its "silenced" word, as the dump prints it), a hotword detector
 * and our own app never are, and an empty list names nobody. Uids below 10000 are skipped here because the parser skips them too, so the dump would not
 * name them either.
 * Known difference, said plainly: an app that started and STOPPED recording before this read is no longer seen on this path.
 */
internal object OtherRecordersLive {

    /** The key the app asks for; the app side uses this constant too, so the two cannot drift. */
    const val DUMP_KEY = "audio_recording_clients"

    /** First line of a live answer; the parser ignores it. */
    const val LIVE_MARKER = "# live recording list"

    /** First line of a fallback answer, followed by a [OtherRecordersWhy.code] and the dump text. */
    const val FALLBACK_PREFIX = "# live list fallback: "

    /** One live capture and the packages of its uid (null = not looked up or unreadable). */
    class Seen(val cap: VoipCallCandidates.RawCap, val packages: Array<String>?)

    /** How long the live read, package lookups included, may take; past it the dump answers. */
    private const val LIVE_CAP_MS = 1_500L

    private const val FIRST_APPLICATION_UID = 10_000
    private val CALL_SOURCES = mapOf(2 to "VOICE_UPLINK", 3 to "VOICE_DOWNLINK", 4 to "VOICE_CALL")

    /** The real read: the live list through [VoipCallCandidatesReads.otherAppCaptures], the dump through [fallback]. */
    fun read(packagesForUid: (Int) -> Array<String>?, fallback: () -> String?): String? {
        val r = VoipCallCandidatesReads.otherAppCaptures(LIVE_CAP_MS, packagesForUid)
        val why = when (r) {
            is BoundedResult.Done -> OtherRecordersWhy.UNREAD
            BoundedResult.Busy -> OtherRecordersWhy.BUSY
            BoundedResult.TimedOut -> OtherRecordersWhy.TIMED_OUT
            is BoundedResult.Threw -> OtherRecordersWhy.THREW
            BoundedResult.NoValue -> OtherRecordersWhy.UNREAD
        }
        return answer((r as? BoundedResult.Done)?.value, why, com.baba.callvault.BuildConfig.APPLICATION_ID, fallback)
    }

    /** [seen] the live list (null = not read, for [unreadWhy]); [fallback] runs the dump, at most once. */
    fun answer(seen: List<Seen>?, unreadWhy: OtherRecordersWhy, ownPackage: String, fallback: () -> String?): String? {
        fun dump(why: OtherRecordersWhy): String? = fallback()?.let { FALLBACK_PREFIX + why.code + "\n" + it }
        if (seen == null) return dump(unreadWhy)
        if (seen.any { it.cap.uid < 0 }) return dump(OtherRecordersWhy.ANONYMISED)
        val lines = ArrayList<String>()
        var riid = 0
        for (s in seen) {
            val c = s.cap
            if (c.uid < FIRST_APPLICATION_UID || c.source == VoipCallCandidates.SOURCE_HOTWORD) continue
            val packages = s.packages
            if (packages == null || packages.size != 1) return dump(OtherRecordersWhy.UNNAMED_UID)
            if (packages[0] == ownPackage) continue
            val name = CALL_SOURCES[c.source] ?: return dump(OtherRecordersWhy.NON_CALL_SOURCE)
            // A paused capture: the dump's own history decides whether it still counts, so the dump answers.
            if (c.active == false) return dump(OtherRecordersWhy.INACTIVE)
            val silence = if (c.silenced == true) "silenced" else "not silenced"
            lines += "rec update riid:${++riid} uid:${c.uid} session:0 src:$name $silence pack:${packages[0]}"
        }
        return (listOf(LIVE_MARKER) + lines).joinToString("\n")
    }
}
