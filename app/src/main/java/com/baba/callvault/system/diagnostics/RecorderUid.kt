/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.server.IRecorderService

/**
 * The uid CallVault's recorder runs as, for the report sections that attribute a microphone or a battery row to it (design
 * W3-G12 §3.5 and §3.6, N2-093, N2-110, N2-111). The standalone recorder and a non-root Shizuku run as the shell user;
 * a root Shizuku (Sui, a root-started Shizuku) runs it as root.
 *
 * Only a POSITIVE reading names the recorder (checklist Q1, Q4): `hostUid()` 2000 is [SHELL]; `hostUid()` 0 is [ROOT] only
 * when `recorderApiLevel()` answers too, because a recorder too old to have `hostUid` reads 0 from the empty reply. Any
 * other answer, no recorder, or a throw is [UNKNOWN], and a section then says the recorder could not be judged.
 */
enum class RecorderUid(val uid: Int?) {
    SHELL(SHELL_UID),
    ROOT(ROOT_UID),
    UNKNOWN(null);

    companion object {
        /** From the two answers; null means the call threw or there was nobody to ask. */
        fun of(hostUid: Int?, recorderApiLevel: Int?): RecorderUid = when {
            hostUid == SHELL_UID -> SHELL
            hostUid == ROOT_UID && recorderApiLevel != null && recorderApiLevel >= 1 -> ROOT
            else -> UNKNOWN
        }

        /**
         * Read once per report from [service]. Two short binder calls to a recorder the report already talks to; a throw
         * (a dead or wedged binder answers with a RemoteException) is [UNKNOWN], never a guess.
         */
        fun read(service: IRecorderService?): RecorderUid {
            if (service == null) return UNKNOWN
            val host = runCatching { service.hostUid() }.getOrNull() ?: return UNKNOWN
            val level = if (host == ROOT_UID) runCatching { service.recorderApiLevel() }.getOrNull() else null
            return of(host, level)
        }

        /** What a battery cut's `recorder_uid=` header says, against [fromService]. A disagreement is [UNKNOWN]. */
        fun fromCutHeader(headerUid: Int?, fromService: RecorderUid): RecorderUid {
            val fromHeader = when (headerUid) {
                SHELL_UID -> SHELL
                ROOT_UID -> ROOT
                else -> UNKNOWN
            }
            return when {
                fromHeader == UNKNOWN -> UNKNOWN
                fromService == UNKNOWN -> fromHeader
                fromService == fromHeader -> fromHeader
                else -> UNKNOWN
            }
        }
    }
}

private const val SHELL_UID = 2000
private const val ROOT_UID = 0
