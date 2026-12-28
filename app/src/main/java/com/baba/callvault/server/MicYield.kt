/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Review N30: the user being heard always wins over our recording.
 *
 * On some phones the most recent starter holds the microphone, so re-taking ours after it went quiet ([VoipCaptureSession])
 * can silence the CALLING app's own capture, and the other person then stops hearing the user. After a re-take the
 * daemon asks Android whether the call app's capture is now silenced; if it is, we give the mic back for the rest of
 * the call and the recording ends as failed (both sides or nothing: never a mic-only rescue).
 *
 * The signal is read from the `RecordingActivityMonitor` section of `dumpsys audio`, which is what the daemon can read
 * for any client: `rec <start|update|stop> riid:<n> uid:<n> session:<n> src:<SRC> [not ]silenced pack:<pkg>`. The
 * app process cannot see other clients' state, and `AudioRecordingConfiguration.isClientSilenced` (API 29) only tells
 * about a record we hold ourselves. Unknown (no dump, no live capture of that uid) keeps today's behaviour.
 */
internal object MicYield {

    enum class Action { KEEP, YIELD }

    /** What Android says about one live capture of the call app. */
    data class ClientState(
        val pack: String, val source: String, val silenced: Boolean,
        val riid: String = "",
        /** Its silenced event comes AFTER our own latest capture start in the dump: we are what silenced it. */
        val silencedAfterOurStart: Boolean = false,
    )

    /** Marks the evidence line inside the capture-health text the recorder hands to the app. */
    const val MARKER = "MIC_CONTENTION"

    /**
     * The yield stays OFF. Giving the mic back ends the WHOLE capture (the rest of the call is not recorded), which
     * trades "the far party stops hearing the user" for "the rest of the call is lost"; and on One UI (Q37) every
     * re-take would produce the evidence. The proper fix is a near capture that does not contend with the call app
     * (research, BabApps #390). What runs instead is the evidence: detected, hardened ([isPositiveEvidence],
     * [confirmed]) and written to the always-on log, so the extent of the problem is measured on real phones.
     */
    const val YIELD_ENABLED = false

    /** Silenced after our re-take: give the mic back. Not silenced, unknown or [yieldEnabled] false: the re-take behaves as before. */
    fun decide(callAppSilenced: Boolean?, yieldEnabled: Boolean = YIELD_ENABLED): Action =
        if (yieldEnabled && callAppSilenced == true) Action.YIELD else Action.KEEP

    const val NO_SESSION = -1

    /**
     * Positive evidence that OUR re-take silenced the call app: its capture is silenced, and that event comes after our
     * own latest capture start (found by our record's session id) with no other client having started the mic in between.
     */
    fun isPositiveEvidence(state: ClientState?): Boolean = state != null && state.silenced && state.silencedAfterOurStart

    /** The second dump agrees: the same capture, still silenced and still ordered after our start. */
    fun confirmed(first: ClientState?, second: ClientState?): Boolean =
        isPositiveEvidence(first) && isPositiveEvidence(second) && first!!.riid.isNotEmpty() && first.riid == second!!.riid

    private val EVENT = Regex(
        """rec (start|update|stop) riid:(\d+) uid:(\d+) session:(\d+) src:(\w+)\s+(not silenced|silenced)\s+pack:(\S+)"""
    )

    /**
     * The state of the call app's live capture, from the latest event of each of its captures, or null when the dump
     * shows none (no dump, a ring that evicted it, or the app is not capturing). Several live captures: silenced if any is.
     */
    fun callAppState(dump: String, uid: Int, ourSession: Int = NO_SESSION): ClientState? {
        if (!VoipAppIdentity.isAppUid(uid)) return null   // the shell (ours) or the platform is never the call app
        class Latest(val state: ClientState, val index: Int)
        class MicStart(val index: Int, val uid: Int, val session: Int)
        val latest = LinkedHashMap<String, Latest?>()
        val micStarts = ArrayList<MicStart>()
        var ourLatestStart = -1
        var index = 0
        for (m in EVENT.findAll(dump)) {
            val (kind, riid, eventUid, session, source, silence, pack) = m.destructured
            index++
            val eventUidInt = eventUid.toIntOrNull() ?: continue
            val sessionInt = session.toIntOrNull() ?: -2
            // Our near capture is a MIC record, found by ITS session id: the shell uid is shared with other recorders.
            if (kind == "start" && source == "MIC") {
                micStarts += MicStart(index, eventUidInt, sessionInt)
                if (ourSession != NO_SESSION && sessionInt == ourSession) ourLatestStart = index
            }
            if (eventUidInt != uid) continue
            latest[riid] = if (kind == "stop") null else Latest(ClientState(pack, source, silence == "silenced", riid), index)
        }
        val live = latest.values.filterNotNull()
        val chosen = live.firstOrNull { it.state.silenced } ?: live.lastOrNull() ?: return null
        // Nobody else may have started the mic between our start and the silenced event: then it is not clear who silenced it.
        val intruder = ourLatestStart >= 0 && micStarts.any {
            it.index > ourLatestStart && it.index < chosen.index && it.uid != uid && it.session != ourSession
        }
        val ordered = chosen.state.silenced && ourLatestStart in 0 until chosen.index && !intruder
        return chosen.state.copy(silencedAfterOurStart = ordered)
    }

    /** The one line the recorder adds to its capture health; no phone numbers or names, only the client and timings. */
    fun evidenceLine(state: ClientState, atMs: Long, retakes: Int, checkMs: Long, action: Action = Action.KEEP, confirmed: Boolean? = null): String =
        "$MARKER: ${state.pack} (src=${state.source}) was silenced after our mic re-take #$retakes, " +
            "seen ${atMs}ms into the capture, check took ${checkMs}ms; " +
            (if (state.silencedAfterOurStart) "its capture was silenced after our own capture start, no other client started the mic between; " else "") +
            (confirmed?.let { if (it) "the same capture was still silenced on a second dump; " else "a second dump did not confirm it; " } ?: "") +
            if (action == Action.YIELD) "action=yielded (our mic released, recording stopped)"
            else "action=kept re-taking (yield is off)"

    /** The silence flag does not establish who caused it. Wall time can include the rest of the call. */
    fun noticeFor(evidence: String, encodedMs: Long? = null, saved: Boolean = false): Int = when (packOf(evidence)) {
        "QUIRK" -> when {
            encodedMs == 0L -> com.baba.callvault.R.string.voip_mic_no_audio
            saved && encodedMs != null && encodedMs in 1L..999L -> com.baba.callvault.R.string.voip_mic_short_saved
            else -> com.baba.callvault.R.string.voip_mic_sharing_ignored_warning
        }
        else -> com.baba.callvault.R.string.voip_mic_yielded_warning
    }

    /** True when the evidence line says the recording was stopped for the user's sake. */
    fun wasYielded(evidence: String): Boolean = evidence.contains("action=yielded")

    /** The evidence line inside [health], or null. */
    fun evidenceIn(health: String?): String? {
        val text = health ?: return null
        val at = text.indexOf("$MARKER:")
        if (at < 0) return null
        return text.substring(at).lineSequence().first().trim()
    }

    private val PACK = Regex("""$MARKER: (\S+) """)

    fun packOf(evidence: String): String? = PACK.find(evidence)?.groupValues?.get(1)
}
