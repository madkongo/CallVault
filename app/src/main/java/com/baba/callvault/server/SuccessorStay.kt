/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** What a successor's delivery to the app came to (W5 G04-D2 §2.10): a three-way answer, so "held by the guard" is not "transport failed". */
internal enum class DeliveryResult { ACCEPTED, REFUSED_OR_HELD, TRANSPORT_FAILED }

internal object DeliveryResults {
    /**
     * [guardAllows]: DeliveryGuard.mayDeliver(authority) (false = the delivery guard HELD it, nothing was sent). [replyAccepted]: null when
     * neither delivery path produced a reply (it threw or reached nothing), else the reply's `accepted` flag.
     */
    fun classify(guardAllows: Boolean, replyAccepted: Boolean?): DeliveryResult = when {
        !guardAllows -> DeliveryResult.REFUSED_OR_HELD
        replyAccepted == null -> DeliveryResult.TRANSPORT_FAILED
        replyAccepted -> DeliveryResult.ACCEPTED
        else -> DeliveryResult.REFUSED_OR_HELD
    }
}

/**
 * Whether a hand-over successor that the app did NOT take stays as the one host or exits (W5 G04-D2 §2.10, replaces r1's accepted "0 hosts"
 * window). It stays only when ALL hold; anything else, unknown included, exits as today ([SuccessorExit]). The case it saves: the app died
 * after the old recorder was killed and before this one was armed, so nobody is left to take it.
 */
internal object SuccessorStay {

    enum class Why { STAY, NOT_TRANSPORT_FAILED, NOT_A_HANDOVER, PARENT_NOT_STALE, PARENT_STILL_THERE, OTHER_HOST_OR_UNKNOWN }

    /**
     * [parentAtStart]: `getppid()` read first thing in main. [stalePid]: the stale daemon's pid from the `ho` argument (null when absent).
     * [parentChangedWithin]: polls up to 1 s and says whether `getppid()` is no longer [parentAtStart] (the stale daemon is gone and the
     * child was re-parented; pid reuse cannot fake this). [otherHosts]: the in-process read-only scan, self excluded; null = unknown.
     * Cheap reads first; the scan only when everything before it held.
     */
    fun decide(
        result: DeliveryResult, handover: Boolean, stalePid: Int?, parentAtStart: Int,
        parentChangedWithin: () -> Boolean, otherHosts: () -> Int?,
    ): Why = when {
        result != DeliveryResult.TRANSPORT_FAILED -> Why.NOT_TRANSPORT_FAILED
        !handover || stalePid == null -> Why.NOT_A_HANDOVER
        // If setsid forked, the parent at start is not the stale daemon: exit.
        parentAtStart != stalePid -> Why.PARENT_NOT_STALE
        !parentChangedWithin() -> Why.PARENT_STILL_THERE
        otherHosts() != 0 -> Why.OTHER_HOST_OR_UNKNOWN
        else -> Why.STAY
    }
}
