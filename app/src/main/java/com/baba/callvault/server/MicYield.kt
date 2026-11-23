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
        /** Its silenced event comes AFTER our own latest capture start in the dump: we are what silenced it. */
        val silencedAfterOurStart: Boolean = false,
    )

    /** Marks the evidence line inside the capture-health text the recorder hands to the app. */
    const val MARKER = "MIC_CONTENTION"

    /**
     * The BLANKET yield: give the mic back whenever the call app reads silenced after a re-take. OFF, and stays off: the
     * flag alone can be stale (the dump ring keeps 50 events, so an evicted `stop` leaves a dead capture "silenced") and
     * Samsung's flags are not trusted (Q37). What is on instead is the per-call yield on positive evidence
     * ([decideOnEvidence], audit #2): only when the call app's silenced event comes AFTER our own capture start. The
     * evidence line says so, every yield is in the always-on log, and the user is told in the specific words.
     */
    const val YIELD_ENABLED = false

    /** Silenced after our re-take: give the mic back. Not silenced, unknown or [yieldEnabled] false: the re-take behaves as before. */
    fun decide(callAppSilenced: Boolean?, yieldEnabled: Boolean = YIELD_ENABLED): Action =
        if (yieldEnabled && callAppSilenced == true) Action.YIELD else Action.KEEP

    const val NO_UID = -1

    /**
     * Whether THIS call shows positive N30 evidence (audit #2): the call app's capture is silenced AND its silenced
     * event comes after our own latest capture start in the dump, i.e. our re-take is what silenced it. Never a guess:
     * a flag that predates our start (stale, an evicted `stop`, or another cause), a dump without our start in it, or
     * an unknown own uid all keep re-taking. Independent of Android's `isClientSilenced` on our record, which Samsung
     * is not trusted to set (Q37): only the ordered events of the call app's own capture count.
     */
    fun decideOnEvidence(state: ClientState?): Action =
        if (state != null && state.silenced && state.silencedAfterOurStart) Action.YIELD else Action.KEEP

    private val EVENT = Regex(
        """rec (start|update|stop) riid:(\d+) uid:(\d+) session:\d+ src:(\w+)\s+(not silenced|silenced)\s+pack:(\S+)"""
    )

    /**
     * The state of the call app's live capture, from the latest event of each of its captures, or null when the dump
     * shows none (no dump, a ring that evicted it, or the app is not capturing). Several live captures: silenced if any is.
     */
    fun callAppState(dump: String, uid: Int, ourUid: Int = NO_UID): ClientState? {
        if (!VoipAppIdentity.isAppUid(uid)) return null   // the shell (ours) or the platform is never the call app
        class Latest(val state: ClientState, val index: Int)
        val latest = LinkedHashMap<String, Latest?>()
        var ourLatestStart = -1
        var index = 0
        for (m in EVENT.findAll(dump)) {
            val (kind, riid, eventUid, source, silence, pack) = m.destructured
            index++
            val eventUidInt = eventUid.toIntOrNull()
            // Our near capture is a MIC record; the far side (submix) starting later says nothing about the mic.
            if (ourUid != NO_UID && eventUidInt == ourUid && kind == "start" && source == "MIC") ourLatestStart = index
            if (eventUidInt != uid) continue
            latest[riid] = if (kind == "stop") null else Latest(ClientState(pack, source, silence == "silenced"), index)
        }
        val live = latest.values.filterNotNull()
        val chosen = live.firstOrNull { it.state.silenced } ?: live.lastOrNull() ?: return null
        return chosen.state.copy(silencedAfterOurStart = chosen.state.silenced && ourLatestStart in 0 until chosen.index)
    }

    /** The one line the recorder adds to its capture health; no phone numbers or names, only the client and timings. */
    fun evidenceLine(state: ClientState, atMs: Long, retakes: Int, checkMs: Long, action: Action = Action.KEEP): String =
        "$MARKER: ${state.pack} (src=${state.source}) was silenced after our mic re-take #$retakes, " +
            "seen ${atMs}ms into the capture, check took ${checkMs}ms; " +
            if (action == Action.YIELD) {
                "action=yielded (our mic released, recording stopped)" +
                    if (state.silencedAfterOurStart) "; evidence: its capture was silenced after our own capture start" else ""
            }
            else "action=kept re-taking (yield is off)"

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
