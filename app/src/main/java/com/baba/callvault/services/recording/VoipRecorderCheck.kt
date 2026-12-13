/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.voip.VoipCallApps.Standing
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holder
import com.baba.callvault.services.recording.CallCandidatesAnswer.Holders
import com.baba.callvault.services.recording.CallCandidatesAnswer.RecSource
import com.baba.callvault.services.recording.CallCandidatesAnswer.Seen
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines

/**
 * The recorder check (BabApps #579 D17): on the dump path, the running RECORD_AUDIO holders the recorder host reads from AppOps can prove
 * "no calling app holds the microphone", so the `dumpsys audio` of a judge is skipped. It rests on two facts: START needs a proven owner
 * among the recorders, and every app recording holds the op while it runs (design §8 F10). The second is checked, not assumed: per
 * binder and recording source the check is UNCALIBRATED (not applied) until a dump agrees with the holder set read with it, and the
 * first confirmed disagreement turns it OFF for every source of that binder for the binder's life.
 *
 * It only ever skips a dump: a held Record tap, an old host, an unread holder set, a source that is not ON, a proven holder, or a
 * voice-communication recording with no app holder (the count check) all read as "dump". Each instance belongs to one binder slot. Its single in-flight lookup has exclusive access.
 */
internal class VoipRecorderCheck(private val record: (SafeLine) -> Unit) {

    enum class Cal { UNCALIBRATED, ON, OFF }

    /** The recording sources the check keeps a state for: a source word not here never gets one, so it always dumps. */
    enum class Source(val audioSource: Int) {
        DEFAULT(0), MIC(1), CAMCORDER(5), VOICE_RECOGNITION(6), VOICE_COMMUNICATION(7), UNPROCESSED(9), VOICE_PERFORMANCE(10),
    }

    /** Why the dump runs. */
    enum class Why { TAP_HELD, OLD_HOST, REC_UNREAD, MARKS_UNREAD, NO_SOURCE, CONTRADICTED, PROVEN_HOLDER, NOT_ON }

    sealed interface Decision {
        /** No calling app holds the microphone: no call is possible, so no dump runs. Never settled, never final. */
        data object NoCall : Decision
        data class Dump(val why: Why) : Decision
    }

    private val on = HashSet<Pair<String, Source>>()
    private val off = HashSet<String>()
    private val offSaid = HashSet<Pair<String, Source>>()
    /** L1: binders whose dump showed a call-voice recording by a platform uid or the host, which holds no app op. */
    private val platformVoice = HashSet<String>()
    private val pushSeen = HashSet<String>()
    private val driftSaid = HashSet<String>()

    fun state(slot: String, source: Source): Cal = when {
        slot in off -> Cal.OFF
        (slot to source) in on -> Cal.ON
        else -> Cal.UNCALIBRATED
    }

    /**
     * One lookup on binder [slot]: [sources] are the recording sources of the app's signature (null: one could not be read), [holders]
     * the holder set read in this lookup, [standing] each holder's standing over every package of its uid ([standingOverUid]).
     */
    fun decide(slot: String, sources: Set<Source>?, holders: Holders, tapHeld: Boolean, marksRead: Boolean, standing: (Holder) -> Standing): Decision {
        if (tapHeld) return Decision.Dump(Why.TAP_HELD)
        when (holders.seen) {
            Seen.ABSENT -> return Decision.Dump(Why.OLD_HOST)
            Seen.UNREAD -> return Decision.Dump(Why.REC_UNREAD)
            Seen.READ, Seen.EMPTY -> Unit
        }
        if (!marksRead) return Decision.Dump(Why.MARKS_UNREAD)
        if (sources.isNullOrEmpty()) return Decision.Dump(Why.NO_SOURCE)
        val apps = appHolders(holders)
        if (Source.VOICE_COMMUNICATION in sources && apps.isEmpty() && slot !in platformVoice) return Decision.Dump(Why.CONTRADICTED)
        if (apps.any { standing(it) != Standing.NONE }) return Decision.Dump(Why.PROVEN_HOLDER)
        if (!sources.all { state(slot, it) == Cal.ON }) return Decision.Dump(Why.NOT_ON)
        return Decision.NoCall
    }

    /**
     * The self-check after a dump on [slot]: each app recorder the dump listed is looked for in [holders], read in the same lookup. Found:
     * its source goes ON. Missing: [confirm] reads the holders once more; still missing turns the binder OFF. A platform-uid or host
     * call-voice recorder is remembered (L1) and checks nothing.
     */
    fun afterDump(slot: String, recorders: List<VoipNormalModePolicy.Recorder>, holders: Holders, confirm: () -> Holders) {
        if (holders.seen != Seen.READ && holders.seen != Seen.EMPTY) return
        val held = appHolders(holders).map { it.uid }.toSet()
        var missing: Pair<VoipNormalModePolicy.Recorder, Source>? = null
        for (r in recorders) {
            val source = Source.entries.firstOrNull { it.name == r.source } ?: continue
            if (!VoipTelGateTrust.isAppUid(r.uid)) {
                if (source == Source.VOICE_COMMUNICATION) platformVoice += slot
                continue
            }
            if (r.uid in held) { if (slot !in off) on += slot to source } else if (missing == null) missing = r to source
        }
        val (recorder, source) = missing ?: return
        if (slot in off) return
        val again = confirm()
        if (again.seen != Seen.READ && again.seen != Seen.EMPTY) return
        if (appHolders(again).any { it.uid == recorder.uid }) return
        off += slot
        on.removeAll { it.first == slot }
        if (offSaid.add(slot to source)) record(SafeLine.of(VoipJudgeLines.DET_REC_CHECK_OFF, Arg.code(source)))
    }

    /** The host's word for how it read the holders: a host that read them pushed and now polls has switched for its life. */
    fun noteSource(slot: String, source: RecSource) {
        if (source == RecSource.PUSH) pushSeen += slot
        if (source == RecSource.POLL && slot in pushSeen && driftSaid.add(slot)) record(SafeLine.of(VoipJudgeLines.DET_REC_CHECK_PUSH_DRIFT))
    }

    fun resetForTest() {
        on.clear(); off.clear(); offSaid.clear(); platformVoice.clear(); pushSeen.clear(); driftSaid.clear()
    }

    companion object {
        private val RECORDING = Regex("""^\d+/(\d+)$""")

        /** The recording sources in a signature's `r=` part; null when one is not a source the check knows. */
        fun sourcesOf(sigValue: String): Set<Source>? {
            val part = sigValue.substringAfter(";r=", "")
            if (part.isEmpty()) return emptySet()
            return part.split(',').map { item ->
                val code = RECORDING.matchEntire(item)?.groupValues?.get(1)?.toIntOrNull() ?: return null
                Source.entries.firstOrNull { it.audioSource == code } ?: return null
            }.toSet()
        }

        /** D17 (r6 L2): a holder's standing is the best of every package its uid has, not only the one AppOps named. */
        fun standingOverUid(holder: Holder, packagesFor: (Int) -> List<String>, standingOf: (String) -> Standing): Standing =
            (packagesFor(holder.uid) + holder.pkg).distinct().map(standingOf).firstOrNull { it != Standing.NONE } ?: Standing.NONE

        private fun appHolders(holders: Holders): List<Holder> = holders.holders.filter { VoipTelGateTrust.isAppUid(it.uid) }
    }
}
