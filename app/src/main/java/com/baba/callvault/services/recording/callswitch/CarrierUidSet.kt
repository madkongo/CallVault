/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

/**
 * The uids whose voice-communication playback is the CARRIER's far side (G02-D3, BabApps #393, design r1.1 §2.3, R1-M4): identified by
 * evidence, never by a uid range. Built by the app (it has a PackageManager; the recorder never takes a Context) and sent to the recorder in
 * the `target` string of every probe, candidate open and switch (`SINK;uids=1000,1001;ims=1`).
 *
 * The set is the system uid, the phone's own uid and the uid of every package that serves the ImsService interface (an IMS package may run
 * under an app uid >= 10000), MINUS the uid of any package in the app-call candidate list (a calling app is never the carrier).
 * Failure mode, stated: an IMS package that does not declare the interface and runs under its own app uid is treated as an app, so the answer
 * is APP_VC_PLAYER, a declared loud failure, never a wrong far side.
 */
class CarrierUidSet(val uids: Set<Int>, val imsFound: Boolean) {

    /** What the live voice-communication players say about the sink (design §2.3 "Rule"). */
    enum class PlayerVerdict {
        /** Every live player is in the set, or there are none (the Fold2's unlisted system track). The sink may carry only the carrier. */
        CARRIER_ONLY,

        /** A player outside the set is live: another app's call audio may be in the sink. */
        FOREIGN,

        /** The read failed: nothing is known, so the sink is never trusted (privacy, R1-M3). */
        UNREADABLE,
    }

    /** What the live players ARE, for the tester's report (V-1), without any uid: the carrier's own system track, another member of the set (phone or an IMS package), or something outside it. */
    enum class PlayerClass { NONE_LIVE, SYSTEM, IN_SET, OUTSIDE, UNREADABLE }

    /** Worst class wins: any player outside the set is OUTSIDE, then a non-system member is IN_SET, then the system uid. A failed read is UNREADABLE, never "none". */
    fun classOf(livePlayerUids: List<Int>?): PlayerClass = when {
        livePlayerUids == null -> PlayerClass.UNREADABLE
        livePlayerUids.isEmpty() -> PlayerClass.NONE_LIVE
        livePlayerUids.any { it !in uids } -> PlayerClass.OUTSIDE
        livePlayerUids.any { it != SYSTEM_UID } -> PlayerClass.IN_SET
        else -> PlayerClass.SYSTEM
    }

    fun classify(livePlayerUids: List<Int>?): PlayerVerdict = when {
        livePlayerUids == null -> PlayerVerdict.UNREADABLE
        livePlayerUids.all { it in uids } -> PlayerVerdict.CARRIER_ONLY
        else -> PlayerVerdict.FOREIGN
    }

    /** `uids=1000,1001;ims=1`, appended to a target after a `;`. */
    fun encode(): String = "uids=${uids.sorted().joinToString(",")};ims=${if (imsFound) 1 else 0}"

    companion object {
        const val SYSTEM_UID = 1000

        /**
         * [imsPackageUids] is null when the PackageManager read failed: the set is then {system, phone} and [imsFound] is false.
         * [appCallCandidateUids] are removed from the whole set.
         */
        fun build(systemUid: Int, phoneUid: Int?, imsPackageUids: Set<Int>?, appCallCandidateUids: Set<Int>): CarrierUidSet {
            val base = buildSet {
                add(systemUid)
                if (phoneUid != null) add(phoneUid)
                if (imsPackageUids != null) addAll(imsPackageUids)
            }
            return CarrierUidSet(base - appCallCandidateUids, imsFound = !imsPackageUids.isNullOrEmpty())
        }

        /** The text after `;` in a target, back to a set. Null when it is absent or malformed (the recorder then treats every player as foreign). */
        fun decode(targetTail: String?): CarrierUidSet? {
            if (targetTail.isNullOrBlank()) return null
            val parts = targetTail.split(';').filter { it.isNotBlank() }.associate { p ->
                val i = p.indexOf('='); if (i < 0) return null
                p.substring(0, i) to p.substring(i + 1)
            }
            val uidText = parts["uids"] ?: return null
            val uids = if (uidText.isEmpty()) emptySet() else uidText.split(',').map { it.toIntOrNull() ?: return null }.toSet()
            val ims = when (parts["ims"]) { "1" -> true; "0", null -> false; else -> return null }
            return CarrierUidSet(uids, ims)
        }
    }
}
