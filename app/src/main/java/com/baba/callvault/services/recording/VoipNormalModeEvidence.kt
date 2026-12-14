/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.content.pm.PackageManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.voip.VoipAnswerSignal
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.data.voip.VoipCallApps.Standing
import com.baba.callvault.data.voip.VoipTelecomDeclared
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

/**
 * What the normal-mode judge needs beyond who owns the voice pair (G03-C, design W2-G03 §4.1): each owner's [standing] and, only when
 * a rule-1 app is the only candidate, Telecom's word ([telecom]). Read on the owners lookup thread, never on the main thread.
 */
class VoipNormalModeEvidence internal constructor(
    val standing: (String) -> Standing,
    val telecom: VoipNormalModePolicy.TelecomReading,
    /** This read counted an unproven pair in the quiet surface (BabApps #579: once per candidate). */
    val notedPair: Boolean = false,
    /** The host could not read Telecom's cheap gate, so it read the full Telecom dump (BabApps #579 round 4, D1): said in the always-on log. */
    val telecomGateUnread: Boolean = false,
    val marksRead: Boolean = true,
    val telecomDump: Boolean = false,
    val rechecked: Boolean = false,
    val telecomEpoch: String? = null,
    val crossed: Boolean = false,
    val acceptedEffect: (() -> Unit)? = null,
    internal val telecomReply: CallCandidatesAnswer.Parsed? = null,
    // A matched startup fallback may retire unrelated proof, never teach from the inferred pair.
    internal val fallbackCleanup: (() -> Unit)? = null,
) {

    companion object {
        /** No owner is a proven calling app: what a judge uses when nothing could be read. */
        val NO_STANDING: (String) -> Standing = { Standing.NONE }

        /**
         * The standing of each owner of the pair comes from what the package declares and the user's marks. Telecom is read only for
         * a judge, only when a proven owner needs it, and a failed read is [VoipNormalModePolicy.TelecomReading.Unread] (it leads to a
         * recording). A pair no rule lets start is counted for the quiet "voice audio seen" surface, and its once-a-day always-on line
         * is written; it never starts anything.
         */
        fun read(
            context: Context,
            pm: PackageManager,
            players: Set<String>,
            recorders: Set<String>,
            judge: Boolean,
            service: IRecorderService,
            callWasActive: Boolean,
            noteUnproven: Boolean = true,
            modern: Boolean = false,
            recheck: Boolean = false,
            requireLive: Boolean = false,
            deferEffects: Boolean = false,
        ): VoipNormalModeEvidence {
            val pair = VoipNormalModePolicy.pairOwners(players, recorders)
            val cleanup = if (judge && deferEffects && !requireLive && !callWasActive) {
                answerCleanup(context, pm, service, players + recorders)
            } else null
            fun accepted(effect: (() -> Unit)?): (() -> Unit)? {
                if (!deferEffects) return null
                if (cleanup == null) return effect
                return { cleanup(); effect?.invoke() }
            }
            val marks = runCatching { AppPreferences(context).getVoipUserCallApps() }
            val marked = marks.getOrDefault(emptySet())
            val standings = pair.associateWith { VoipCallApps.standing(it, VoipTelecomDeclared.declares(pm, it), marked) }
            val standing = { pkg: String -> standings[pkg] ?: Standing.NONE }
            val unproven = judge && pair.isNotEmpty() && VoipNormalModePolicy.provenOwners(pair, standing).isEmpty() && !callWasActive
            val noted = unproven && noteUnproven && marks.isSuccess
            if (!judge || !requireLive && !VoipNormalModePolicy.needsTelecomRead(pair, standing)) {
                val note = if (noted) pairNote(context, pair) else null
                if (!deferEffects) note?.invoke()
                return VoipNormalModeEvidence(standing, VoipNormalModePolicy.TelecomReading.NotNeeded, noted,
                    marksRead = marks.isSuccess, acceptedEffect = accepted(note))
            }
            if (VoipNormalModePolicy.provenOwners(pair, standing).isEmpty()) {
                return VoipNormalModeEvidence(standing, VoipNormalModePolicy.TelecomReading.NotNeeded, marksRead = marks.isSuccess)
            }
            val trust = if (modern) VoipTelGateTrust.get(context) { CallEndLog.record(context, it) } else null
            val trusted = trust?.readsFresh() == false
            val fresh = modern && (!trusted || recheck)
            val answer = VoipIdentityReader.judgeTelecom(service, modern, fresh)
            val fields = answer.judge
            val owner = VoipNormalModePolicy.provenOwners(pair, standing).let { owners ->
                owners.firstOrNull { it in fields.self.pkgs } ?: owners.first()
            }
            val at = android.os.SystemClock.elapsedRealtime()
            val learn: (() -> Unit)? = if (trust == null || requireLive || !marks.isSuccess) null else ({
                trust.judge(fields, owner, fresh, at,
                    { pkg -> runCatching { pm.getPackageUid(pkg, 0) }.getOrNull() }, VoipTelephonyGate.managedCallInProgress(context))
                Unit
            })
            if (!deferEffects) learn?.invoke()
            val telecom = VoipIdentityReader.telecomReadingOf(answer)
            val fallbackCleanup = if (requireLive && judge && deferEffects && !callWasActive && marks.isSuccess &&
                players.singleOrNull() == owner && telecom is VoipNormalModePolicy.TelecomReading.Live && owner in telecom.packages) {
                answerCleanup(context, pm, service, players + recorders)
            } else null
            return VoipNormalModeEvidence(standing, telecom, noted, answer.telGateUnread,
                marks.isSuccess, fresh || fields.gate != CallCandidatesAnswer.Gate.NONE, trusted && recheck,
                fields.epoch.takeIf { modern && it.seen == CallCandidatesAnswer.Seen.READ }?.let { "${it.nonce}:${it.deaths ?: "unlinked"}" },
                modern && fields.epoch.seen == CallCandidatesAnswer.Seen.READ && fields.gate == CallCandidatesAnswer.Gate.ABSENT,
                accepted(learn), answer, fallbackCleanup)
        }

        // Probe only learned answer proof. User marks and the current audio owners are never candidates.
        private fun answerCleanup(
            context: Context, pm: PackageManager, service: IRecorderService, active: Set<String>,
        ): (() -> Unit)? {
            val sequence = VoipJudgeHistory.state.sigSeq
            val proof = try {
                VoipAnswerSignal.provenSet(context)
            } catch (failure: RuntimeException) {
                AppLogger.w("CV:VoipJudge", "Cannot read answer proof: ${failure.javaClass.simpleName}")
                return null
            }
            val absent = proof.filterTo(mutableSetOf()) { it !in active && missing(pm, it) }
            if (absent.isEmpty()) return null
            return {
                val gone = absent.filterTo(mutableSetOf()) { missing(pm, it) }
                if (gone.isNotEmpty() && RecorderConnection.service === service && VoipJudgeHistory.state.sigSeq == sequence &&
                    !VoipAnswerSignal.prune(context) { it !in gone }) {
                    AppLogger.w("CV:VoipJudge", "Could not save answer proof cleanup")
                }
            }
        }

        @Suppress("DEPRECATION")
        private fun missing(pm: PackageManager, pkg: String): Boolean = try {
            pm.getPackageInfo(pkg, 0)
            false
        } catch (_: PackageManager.NameNotFoundException) {
            true
        } catch (failure: RuntimeException) {
            AppLogger.w("CV:VoipJudge", "Cannot check installation: ${failure.javaClass.simpleName}")
            false
        }

        private fun pairNote(context: Context, pair: Set<String>): () -> Unit = {
            val now = System.currentTimeMillis()
            for (pkg in pair.sorted()) {
                if (VoipCallApps.notePairNotCalling(context, pkg, now)) {
                    CallEndLog.record(context, SafeLine.of(VoipLines.DET_NOT_CALLING_APP, Arg.pkg(pkg)))
                }
            }
        }

        /** Telecom is asked ([readTelecom]) only by a judge, and only when a proven owner needs it; otherwise it is NotNeeded. */
        fun assemble(
            pair: Set<String>,
            standing: (String) -> Standing,
            judge: Boolean,
            notedPair: Boolean = false,
            readTelecom: () -> VoipNormalModePolicy.TelecomReading,
        ): VoipNormalModeEvidence {
            val telecom = if (judge && VoipNormalModePolicy.needsTelecomRead(pair, standing)) readTelecom()
            else VoipNormalModePolicy.TelecomReading.NotNeeded
            return VoipNormalModeEvidence(standing, telecom, notedPair)
        }
    }
}
