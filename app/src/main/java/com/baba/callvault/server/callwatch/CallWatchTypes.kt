/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.StoppedReturnPolicy

/** One pushed call-state change (design §5.3). [reg] names the registration (`default` or `sub<N>`); never a number, only whether one came. */
data class CallPush(val reg: String, val edge: Edge, val subId: Int? = null, val hasNumber: Boolean = false)

enum class Edge(val isStart: Boolean, val isIdle: Boolean, val precise: Boolean) {
    PRECISE_INCOMING(true, false, true), PRECISE_DIALING(true, false, true), PRECISE_ALERTING(true, false, true),
    PRECISE_ACTIVE(false, false, true), PRECISE_HOLDING(false, false, true), PRECISE_IDLE(false, true, true),
    PLAIN_RINGING(true, false, false), PLAIN_OFFHOOK(true, false, false), PLAIN_IDLE(false, true, false);

    /** Incoming / outgoing as far as this edge tells; null when it cannot (OFFHOOK after a missed RINGING). */
    val incoming: Boolean?
        get() = when (this) {
            PRECISE_INCOMING, PLAIN_RINGING -> true
            PRECISE_DIALING, PRECISE_ALERTING -> false
            else -> null
        }
}

/** The installed check (§5.4 step 3, r2 H5 / r4 L1). */
enum class PkgState { PRESENT, APK_MOVED, UNINSTALLED, UNREADABLE }

/** The app's decision for its call (`noteCallDecision`, §5.4). */
enum class AppDecision { RECORDING, SKIP, OFFER, DEFER_ANSWER;
    companion object { fun parse(s: String?): AppDecision? = entries.firstOrNull { it.name == s } }
}

/** What the watch reads from the phone, a port so the core runs on the JVM with fakes. */
interface WatchEnv {
    fun elapsed(): Long
    fun wall(): Long
    fun pkg(): PkgState
    /** `isPackageStoppedForUser` now; null = unreadable. */
    fun isStopped(): Boolean?
    /** `IdleDeathReturn.ProcessList.mainRunning`: true, false (whole list read, no match) or null (unreadable). */
    fun mainRunning(): Boolean?
    /** The recorder's capture latch is held; with no watch session of this episode, that capture is the app's (r4 M4). */
    fun recorderBusy(): Boolean = false
}

/**
 * The capture side (slice 3). [start] claims the shared latch and starts the capture into a spare; it answers what happened. The slice-1
 * core runs with [NoCapture], which forces every would-be capture to COUNT_ONLY (`why=slice1`).
 */
interface WatchCapture {
    enum class Claim { STARTED, APP_OWNS, LATCH_BUSY, NO_SPARE, FAILED }
    fun start(sessionId: String, incoming: Boolean?, flags: Set<String>): Claim
    fun stop(sessionId: String, cause: String)
    /** Facts for the session's facts file (§5.6): written at start, IDLE and end; closed words and times only, never a number. */
    fun note(sessionId: String, facts: Map<String, String>) = Unit
    val enabled: Boolean

    object NoCapture : WatchCapture {
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>) = Claim.FAILED
        override fun stop(sessionId: String, cause: String) = Unit
        override val enabled = false
    }
}

/** §5.4 step 4: the death-time verdict → the watch's word; null = go on. */
object StoppedMap {
    fun skip(v: StoppedReturnPolicy.Verdict?): String? = when (v) {
        StoppedReturnPolicy.Verdict.NOT_STOPPED, StoppedReturnPolicy.Verdict.RETURN_AFTER_OEM, StoppedReturnPolicy.Verdict.CAP_DAY -> null
        StoppedReturnPolicy.Verdict.STOPPED_BY_USER -> "SKIP_USER_STOPPED"
        StoppedReturnPolicy.Verdict.STOPPED_AFTER_KILL -> "SKIP_STOPPED_AFTER_KILL"
        StoppedReturnPolicy.Verdict.STOPPED_CAUSE_UNKNOWN, StoppedReturnPolicy.Verdict.STOPPED_UNKNOWN, null -> "SKIP_STOPPED_UNKNOWN"
    }
}
