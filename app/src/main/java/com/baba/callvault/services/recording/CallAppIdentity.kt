/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.State

/**
 * Which app an app call belongs to, decided from every source the recorder read (G03-A, BabApps #450 and #433, §2.2).
 *
 * #450: a Devyce call was named after Teams, because Teams owned the audio mode, and skipped because Teams was switched
 * off. The owner's rule since: the call belongs to the app that owns the live call-voice CAPTURE, cross-checked with the
 * call-voice PLAYBACK, the audio-mode owner and Telecom. Sources that disagree never skip: the call is recorded and
 * labelled after the capture owner.
 *
 * Only [Kind.CONFIRMED] can lead to a skip: a VOICE_COMMUNICATION capture AND a call-voice player of the same app, with no
 * other app in either, the mode owner that app or nobody (read, not unreadable), and no Telecom call of another app. A
 * dictation, recorder or assistant app captures with MIC or recognition and plays no call-voice track, so it is never
 * CONFIRMED, and switching it off can never skip a WhatsApp call (H1).
 */
internal object CallAppIdentity {

    enum class Kind { CONFIRMED, DISAGREE, CAPTURE_ONLY, PLAYBACK_ONLY, PENDING, UNKNOWN }

    /** What a uid is, for this decision. */
    sealed interface UidApp {
        /** A calling app (VoipCallAppFilter.isCallApp), its launchable package. */
        data class Pkg(val name: String) : UidApp

        /** System UI or another platform component: never a call, left out. */
        object NotCallApp : UidApp

        /** No visible package: still somebody, compared by uid, never "excluded". */
        object Unknown : UidApp
    }

    data class App(val uid: Int, val pkg: String?)

    data class Identity(val kind: Kind, val label: App?, val why: String?)

    data class Verdict(
        val identity: Identity,
        /** The excluded package this read would skip, or null: only a CONFIRMED read of an excluded app with a read mode. */
        val skipCandidate: String?,
        /** A non-excluded app had a call-voice capture or player in this read (blocks any late discard, §2.3). */
        val nonExcludedSeen: Boolean,
        /** CAP was unreadable (anonymised, failed, old recorder): feeds IdentityReadability (§2.6). */
        val capUnread: Boolean,
        /** `cap=[…] play=[…] mode=[…] tel=… -> KIND(why)`: package names and uids only. */
        val summary: String,
        /** An excluded app owned the call voice (CONFIRMED) but the mode was unreadable, so the skip was blocked (A1-2). */
        val modeBlockedPkg: String? = null,
    ) {
        val isSkipCandidate: Boolean get() = skipCandidate != null
    }

    /** No read at all (no recorder, a timeout, a start without a read): recorded, unnamed, never a skip. */
    val UNKNOWN_VERDICT: Verdict = Verdict(Identity(Kind.UNKNOWN, null, "no read"), null, false, true, "no read -> UNKNOWN")

    fun decide(c: CallCandidatesAnswer.Parsed, appFor: (Int) -> UidApp, excluded: Set<String>): Verdict {
        if (c.unknown) {
            return Verdict(Identity(Kind.UNKNOWN, null, "old recorder or no answer"), null, false, true, "old recorder -> UNKNOWN")
        }
        val known = HashMap<Int, App?>()
        fun app(uid: Int): App? = known.getOrPut(uid) {
            when (val a = appFor(uid)) {
                is UidApp.Pkg -> App(uid, a.name)
                UidApp.Unknown -> App(uid, null)
                UidApp.NotCallApp -> null
            }
        }
        val capApps = c.caps.mapNotNull { cap -> app(cap.uid)?.let { it to cap } }
        val vcCap = capApps.filter { it.second.isVoiceComm }.map { it.first }.distinctBy { it.uid }
        val players = c.players.mapNotNull { app(it) }.distinctBy { it.uid }
        val capRead = c.capState == State.READ || c.capState == State.EMPTY
        val playRead = c.playState == State.READ || c.playState == State.EMPTY
        val modeApp = c.modeUid?.let { app(it) ?: App(it, null) }

        val identity = when {
            capRead && vcCap.size == 1 -> {
                val p = vcCap.single()
                when {
                    playRead && players.isNotEmpty() && players.any { it.uid != p.uid } -> Identity(Kind.DISAGREE, p, "play")
                    playRead && players.isNotEmpty() -> when {
                        c.modeState == State.READ && c.modeUid != p.uid -> Identity(Kind.DISAGREE, p, "mode")
                        c.telState == State.READ && c.telPackages.any { it != p.pkg } -> Identity(Kind.DISAGREE, p, "tel")
                        else -> Identity(Kind.CONFIRMED, p, null)
                    }
                    else -> Identity(Kind.CAPTURE_ONLY, p, null)
                }
            }
            capRead && vcCap.size > 1 -> {
                val alsoPlaying = vcCap.filter { cap -> players.any { it.uid == cap.uid } }
                Identity(Kind.DISAGREE, alsoPlaying.singleOrNull(), "cap")
            }
            playRead && players.isNotEmpty() -> Identity(Kind.PLAYBACK_ONLY, null, null)
            else -> Identity(Kind.PENDING, null, null)
        }

        val confirmedPkg = identity.label?.pkg.takeIf { identity.kind == Kind.CONFIRMED }
        val modeAllowsSkip = c.modeState == State.EMPTY || (c.modeState == State.READ && c.modeUid == identity.label?.uid)
        val skip = confirmedPkg?.takeIf { it in excluded && modeAllowsSkip }
        val nonExcluded = (vcCap + players).any { it.pkg == null || it.pkg !in excluded }
        val summary = "cap=${capText(c, capApps)} play=${appsText(c.playState, players)} mode=${modeText(c, modeApp)} " +
            "tel=${telText(c)} -> ${identity.kind}${identity.why?.let { "($it)" } ?: ""}"
        val modeBlocked = confirmedPkg?.takeIf { it in excluded && !modeAllowsSkip }
        return Verdict(identity, skip, nonExcluded, c.capState == State.UNREAD, summary, modeBlocked)
    }

    private fun capText(c: CallCandidatesAnswer.Parsed, caps: List<Pair<App, CallCandidatesAnswer.Cap>>): String = when (c.capState) {
        State.READ -> if (caps.isEmpty()) "empty" else caps.joinToString(", ", "[", "]") { (a, cap) -> "${a.uid} ${a.pkg ?: "?"} ${cap.source}" }
        else -> c.capState.word()
    }

    private fun appsText(state: State, apps: List<App>): String = when (state) {
        State.READ -> if (apps.isEmpty()) "empty" else apps.joinToString(", ", "[", "]") { "${it.uid} ${it.pkg ?: "?"}" }
        else -> state.word()
    }

    private fun modeText(c: CallCandidatesAnswer.Parsed, mode: App?): String =
        if (c.modeState == State.READ && mode != null) "[${mode.uid} ${mode.pkg ?: "?"}]" else c.modeState.word()

    private fun telText(c: CallCandidatesAnswer.Parsed): String =
        if (c.telState == State.READ) c.telPackages.joinToString(",") else c.telState.word()

    private fun State.word(): String = when (this) {
        State.READ -> "read"
        State.EMPTY -> "empty"
        State.UNREAD -> "unread"
        State.NOT_READ -> "not-read"
    }
}
