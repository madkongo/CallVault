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
class VoipNormalModeEvidence(
    val standing: (String) -> Standing,
    val telecom: VoipNormalModePolicy.TelecomReading,
    /** This read counted an unproven pair in the quiet surface (BabApps #579: once per candidate). */
    val notedPair: Boolean = false,
    /** The host could not read Telecom's cheap gate, so it read the full Telecom dump (BabApps #579 round 4, D1): said in the always-on log. */
    val telecomGateUnread: Boolean = false,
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
        ): VoipNormalModeEvidence {
            val pair = VoipNormalModePolicy.pairOwners(players, recorders)
            // A package that is gone starts unseen and unproven if it comes back (M11.6); once per judge, on this thread.
            if (judge) runCatching { VoipCallApps.pruneGone(context) { pkg -> runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess } }
            val marked = runCatching { AppPreferences(context).getVoipUserCallApps() }.getOrDefault(emptySet())
            val standings = pair.associateWith { VoipCallApps.standing(it, VoipTelecomDeclared.declares(pm, it), marked) }
            val standing = { pkg: String -> standings[pkg] ?: Standing.NONE }
            val unproven = judge && pair.isNotEmpty() && VoipNormalModePolicy.provenOwners(pair, standing).isEmpty() && !callWasActive
            if (unproven && noteUnproven) {
                val now = System.currentTimeMillis()
                for (pkg in pair.sorted()) {
                    if (VoipCallApps.notePairNotCalling(context, pkg, now)) {
                        CallEndLog.record(context, SafeLine.of(VoipLines.DET_NOT_CALLING_APP, Arg.pkg(pkg)))
                    }
                }
            }
            var gateUnread = false
            val evidence = assemble(pair, standing, judge, notedPair = unproven && noteUnproven) {
                VoipIdentityReader.readTelecomGated(context, service).also { gateUnread = it.second }.first
            }
            return VoipNormalModeEvidence(evidence.standing, evidence.telecom, evidence.notedPair, gateUnread)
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
