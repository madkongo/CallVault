/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallCandidatesAnswer.State
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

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
        /** [summary] as a typed line (#484 R2): the packages are [Arg.pkg], the uids [Arg.uid], every other word a template. Null for a hand-built verdict. */
        val summaryLine: SafeLine? = null,
        val silencedApp: App? = null,
        val clearApps: Set<App> = emptySet(),
    ) {
        val isSkipCandidate: Boolean get() = skipCandidate != null
    }

    /** No read at all (no recorder, a timeout, a start without a read): recorded, unnamed, never a skip. */
    val UNKNOWN_VERDICT: Verdict = Verdict(Identity(Kind.UNKNOWN, null, "no read"), null, false, true, "no read -> UNKNOWN", summaryLine = SafeLine.of(VoipLines.ID_NO_READ))

    fun decide(c: CallCandidatesAnswer.Parsed, appFor: (Int) -> UidApp, excluded: Set<String>): Verdict {
        if (c.unknown) {
            return Verdict(Identity(Kind.UNKNOWN, null, "old recorder or no answer"), null, false, true, "old recorder -> UNKNOWN", summaryLine = SafeLine.of(VoipLines.ID_OLD_RECORDER))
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
        val line = summaryLine(c, capApps, players, modeApp, identity)
        // A call may replace its VC input with MIC. A sole call player can identify that MIC.
        val owner = identity.label ?: players.singleOrNull()
        // As in CallAppGuard, one working input wins even while a silenced sibling is still listed.
        val clear = if (identity.kind == Kind.DISAGREE) emptySet() else capApps
            .filter { (app, input) -> (owner == null || app == owner) && input.silenced == false }
            .map { it.first }.toSet()
        val silenced = owner?.takeIf { candidate ->
            identity.kind != Kind.DISAGREE && !candidate.pkg.isNullOrBlank() && candidate !in clear &&
                capApps.any { (app, input) -> app == candidate && input.silenced == true }
        }
        return Verdict(identity, skip, nonExcluded, c.capState == State.UNREAD, summary, modeBlocked, line, silenced, clear)
    }

    private fun stateWord(state: State): Arg = Arg.line(
        SafeLine.of(
            when (state) {
                State.READ -> VoipLines.ID_STATE_READ
                State.EMPTY -> VoipLines.ID_STATE_EMPTY
                State.UNREAD -> VoipLines.ID_STATE_UNREAD
                State.NOT_READ -> VoipLines.ID_STATE_NOT_READ
            },
        ),
    )

    private fun pkgOrQuestion(pkg: String?): Arg = if (pkg != null) Arg.pkg(pkg) else Arg.line(SafeLine.of(VoipLines.ID_UNKNOWN_PKG))

    private fun bracketed(items: List<Arg>): Arg = Arg.line(SafeLine.of(VoipLines.ID_LIST, Arg.list(items, ListSep.COMMA)))

    /** The recorder's short capture-source name (a closed table of its own, or `S<n>`), as words. */
    private fun sourceWord(source: String): Arg = Arg.line(
        when (source) {
            "VC" -> SafeLine.of(VoipLines.ID_SRC_VC)
            "MIC" -> SafeLine.of(VoipLines.ID_SRC_MIC)
            "DEFAULT" -> SafeLine.of(VoipLines.ID_SRC_DEFAULT)
            "CAMCORDER" -> SafeLine.of(VoipLines.ID_SRC_CAMCORDER)
            "UNPROCESSED" -> SafeLine.of(VoipLines.ID_SRC_UNPROCESSED)
            "PERFORMANCE" -> SafeLine.of(VoipLines.ID_SRC_PERFORMANCE)
            "RECOGNITION" -> SafeLine.of(VoipLines.ID_SRC_RECOGNITION)
            "SUBMIX" -> SafeLine.of(VoipLines.ID_SRC_SUBMIX)
            "ECHO_REFERENCE" -> SafeLine.of(VoipLines.ID_SRC_ECHO_REFERENCE)
            "HOTWORD" -> SafeLine.of(VoipLines.ID_SRC_HOTWORD)
            else -> source.removePrefix("S").toIntOrNull()?.let { SafeLine.of(VoipLines.ID_SRC_OTHER, Arg.status(it)) }
                ?: SafeLine.of(VoipLines.ID_UNLISTED, Arg.key(source), Arg.count(source.length))
        },
    )

    private fun summaryLine(
        c: CallCandidatesAnswer.Parsed,
        caps: List<Pair<App, CallCandidatesAnswer.Cap>>,
        players: List<App>,
        mode: App?,
        identity: Identity,
    ): SafeLine {
        fun app(a: App) = SafeLine.of(VoipLines.ID_APP, Arg.uid(a.uid), pkgOrQuestion(a.pkg))
        val cap = if (c.capState == State.READ) {
            if (caps.isEmpty()) Arg.line(SafeLine.of(VoipLines.ID_STATE_EMPTY))
            else bracketed(caps.map { (a, x) -> Arg.line(SafeLine.of(VoipLines.ID_CAP, Arg.uid(a.uid), pkgOrQuestion(a.pkg), sourceWord(x.source))) })
        } else stateWord(c.capState)
        val play = if (c.playState == State.READ) {
            if (players.isEmpty()) Arg.line(SafeLine.of(VoipLines.ID_STATE_EMPTY)) else bracketed(players.map { Arg.line(app(it)) })
        } else stateWord(c.playState)
        val modeArg = if (c.modeState == State.READ && mode != null) bracketed(listOf(Arg.line(app(mode)))) else stateWord(c.modeState)
        val tel = if (c.telState == State.READ) Arg.list(c.telPackages.map { Arg.pkg(it) }, ListSep.COMMA_TIGHT) else stateWord(c.telState)
        val why = identity.why?.let { w ->
            Arg.line(SafeLine.of(VoipLines.ID_WHY, Arg.line(whyWord(w))))
        } ?: Arg.line(SafeLine.of(com.baba.callvault.utils.safelog.templates.CallLines.WORD_EMPTY))
        return SafeLine.of(VoipLines.ID_SUMMARY, cap, play, modeArg, tel, Arg.code(identity.kind), why)
    }

    /** The identity's reasons are this file's own fixed words. */
    private fun whyWord(why: String): SafeLine = when (why) {
        "cap" -> SafeLine.of(VoipLines.ID_WHY_CAP)
        "play" -> SafeLine.of(VoipLines.ID_WHY_PLAY)
        "mode" -> SafeLine.of(VoipLines.ID_WHY_MODE)
        "tel" -> SafeLine.of(VoipLines.ID_WHY_TEL)
        else -> SafeLine.of(VoipLines.ID_UNLISTED, Arg.key(why), Arg.count(why.length))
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
