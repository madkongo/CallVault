/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

/** Which source the far side of the carrier recording comes from. The user's side is always the voice call's own near channel (K3 aside). */
enum class FarChoice { VC_FAR, SINK }

/** Every reason a decision stays, and every code a declared failure carries (design r1.1 §2.2, §3.1). A closed list: it is logged as it is. */
enum class RouteReason {
    // staying (forward conditions, in the order they are checked)
    NOT_MANAGED, MODE_POINTS_HERE, MODE_UNKNOWN, NO_IN_CALL_BEFORE, APP_CALL_HELD,
    MIX_NOT_ARMED, MIX_TOO_LATE, MIX_UNAVAILABLE, RECORDER_OLD, USER_OFF, MIX_UNKNOWN,
    ENGINE_CANNOT_SWITCH, ROUTE_RUNS_UNSUPPORTED, ROUTE_FAR_UNPROVABLE, FAR_NOT_LOST,
    NEAR_LOST, NEAR_TEST_UNSURE,
    PROBE_SILENT, PROBE_UNAVAILABLE, APP_VC_PLAYER, PROBE_UNSAFE, MAX_PROBES,
    CAP_SPENT, BACKOFF, FAIL_SAME_MODE,

    // going on
    PROBE_NEEDED, FAR_LOST_SWITCH, LEARNED_FLIP, RECONCILED, SHIPPED_AT_START, SHIPPED_MID_CALL, SHIPPED_NO_SIDE, SHIPPED_NO_MAP, SHIPPED_RUNS_UNSUPPORTED, SHIPPED_NEW_ROUTE_REFUSED, BACK_MODE_IN_CALL, BACK_CHOSEN_FAR_LOST, BACK_FOREIGN_PLAYER, BACK_WAITING,

    // declared (§3.1)
    SWITCH_NO_FAR_SIDE, CHOSEN_FAR_LOST, CAP_SPENT_FAR_ZERO, LOST_SIDE_NO_ROUTE, NO_SIDE_NO_MIC, DECIDE_ERROR, RELEASE_UNPROVEN, MIX_WOULD_MUTE_USER,
}

enum class RouteAction { STAY, PROBE, SWITCH_SINK, SWITCH_VC_FAR, DECLARE }

/** [blockedBy] is, for LOST_SIDE_NO_ROUTE, the guard that kept every switch away (the table in §3.1). */
data class RouteDecision(val action: RouteAction, val reason: RouteReason, val blockedBy: RouteReason? = null)

enum class CallRead { UP, DOWN, UNKNOWN }
enum class ModeKind { IN_CALL, IN_COMMUNICATION, NOT_A_CALL, UNKNOWN }
enum class MixAnswer { READY, NOT_ARMED, TOO_LATE, UNAVAILABLE, RECORDER_OLD, USER_OFF, UNKNOWN }
enum class ProbeState { NOT_RUN, HEARD, SILENT, UNAVAILABLE, APP_VC_PLAYER, UNSAFE }

/** What is known about which VOICE_CALL channel is the user (design §2.1, §2.2 condition 7). */
enum class NearKnowledge { MAP_LEARNED, INFERRED_NEAR, NEAR_TEST_NEEDED, NEAR_LOST, UNSURE, UNKNOWN, MIXED_OR_MONO, RUNS_UNSUPPORTED }

/** The mutable facts of one call's route, as an immutable value: each step returns a new one (the only writer is `cv-route`). */
data class RouteState(
    val far: FarChoice = FarChoice.VC_FAR,
    val switchesUsed: Int = 0,
    val lastSwitchAtMs: Long? = null,
    val probesUsed: Int = 0,
    /** The mode epoch in which a forward switch's far gate failed (L2): no forward switch until the mode changes again. */
    val forwardBarredEpoch: Int? = null,
    /** Counted time the decision itself threw (L6): it counts toward the declaration. */
    val decideErrorMs: Long = 0L,
) {
    fun afterSwitch(to: FarChoice, nowMs: Long) = copy(far = to, switchesUsed = switchesUsed + 1, lastSwitchAtMs = nowMs)
    fun afterForwardGateFail(modeEpoch: Int, nowMs: Long) = copy(far = FarChoice.VC_FAR, switchesUsed = switchesUsed + 1, lastSwitchAtMs = nowMs, forwardBarredEpoch = modeEpoch)
    fun afterProbe() = copy(probesUsed = probesUsed + 1)
}

/** Everything a decision reads, all read fresh by the caller (design §2.1). Counted runs already exclude hold, pre-ACTIVE and gap windows. */
data class RouteInputs(
    val nowMs: Long,
    val managedCall: CallRead,
    val mode: ModeKind,
    val modeEpoch: Int,
    val inCallSeenFirst: Boolean,
    val voiceCommPlayerExists: Boolean,
    val appCallHeld: Boolean,
    val mix: MixAnswer,
    val engineCanSwitch: Boolean,
    val near: NearKnowledge,
    /** VOICE_CALL's far channel, at exact zero for this long (counted). */
    val vcFarRunMs: Long,
    /** The sink's far run while it is selected (counted). */
    val sinkFarRunMs: Long,
    /** VOICE_CALL's far channel had sound within VC_FAR_RECENT_SOUND_MS. */
    val vcFarHasRecentSound: Boolean,
    val probe: ProbeState,
    /** The learned route says this phone flips to the sink in this mode (design §2.5): the run wait is skipped, the probe still runs. */
    val learnedFlip: Boolean = false,
    /** The recorder reported that a voice-communication player outside the carrier set appeared and it deselected the sink (R1-M3). */
    val foreignPlayerSeen: Boolean = false,
    /** The user's VOICE_CALL channel when known (the learned map or the override); the source spans of the file name it. Null = unknown. */
    val nearChannel: Int? = null,
    /** The far source the recorder itself says it is on (the last CHECK's `far=`); null when it was not asked or did not answer. The route's belief follows it after an UNKNOWN switch (r5 H3). */
    val recorderFar: FarChoice? = null,
    /** The user's VOICE_CALL channel at exact zero for this long (counted); 0 when it has sound or is unknown. Both sides gone is NO_SIDE_NO_MIC, not "only your side" (r5 M3). */
    val nearRunMs: Long = 0L,
)

/**
 * The pure decision of #393 (design W5-G02-D3 r1.1 §2.2, §3.1; replaces WifiCallRoute.decide). No maker is read here: there is no maker
 * input and no platform class at all (guard test). Every path out of a lost far side is a switch, a declared failure, or a stay that is still counting
 * toward the declaration.
 */
object CallSourceRoute {

    fun decide(s: RouteState, i: RouteInputs): RouteDecision =
        if (s.far == FarChoice.VC_FAR) forward(s, i) else back(s, i)

    /** A throw inside [decide] counts toward DECLARE_MS (L6); the caller passes the length of the tick that threw. */
    fun decideSafely(s: RouteState, i: RouteInputs, tickMs: Long, decide: (RouteState, RouteInputs) -> RouteDecision = ::decide): Pair<RouteDecision, RouteState> =
        try { decide(s, i) to s.copy(decideErrorMs = 0L) } catch (e: Exception) {
            val ms = s.decideErrorMs + tickMs
            val d = if (ms >= SwitchThresholds.DECLARE_MS) RouteDecision(RouteAction.DECLARE, RouteReason.DECIDE_ERROR) else RouteDecision(RouteAction.STAY, RouteReason.DECIDE_ERROR)
            d to s.copy(decideErrorMs = ms)
        }

    private fun stay(r: RouteReason) = RouteDecision(RouteAction.STAY, r)

    private fun forward(s: RouteState, i: RouteInputs): RouteDecision {
        val blocked = forwardBlock(s, i)
        if (blocked is Go) return RouteDecision(blocked.action, blocked.reason)
        val why = (blocked as Block).reason
        // The far side has been lost for the whole declaration time and nothing switched: say so (§3.1), never stay silent.
        val lost = i.vcFarRunMs >= SwitchThresholds.DECLARE_MS
        if (lost && why !in NOT_A_GUARD) {
            return when {
                // Both of VOICE_CALL's channels are gone (the #45 Fold2 shape) and no route was possible: the user's side is missing too, so the notice must not say "only your side" (§4.5, r5 M3).
                i.nearRunMs >= SwitchThresholds.DECLARE_MS -> RouteDecision(RouteAction.DECLARE, RouteReason.NO_SIDE_NO_MIC, why)
                why == RouteReason.CAP_SPENT -> RouteDecision(RouteAction.DECLARE, RouteReason.CAP_SPENT_FAR_ZERO)
                s.switchesUsed > 0 -> RouteDecision(RouteAction.DECLARE, RouteReason.SWITCH_NO_FAR_SIDE, why)
                else -> RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, why)
            }
        }
        return stay(why)
    }

    private sealed class Step
    private class Block(val reason: RouteReason) : Step()
    private class Go(val action: RouteAction, val reason: RouteReason) : Step()

    /** Reasons that are not a guard that keeps a switch away for good: the far side is not lost yet, the call is not a Wi-Fi call (IN_CALL, or not read as a managed call), the back-off ends by itself, or #416 judges a lost near side, and a mixed capture's far run cannot be read at all (D3-4: log-only). */
    private val NOT_A_GUARD = setOf(
        RouteReason.FAR_NOT_LOST, RouteReason.BACKOFF, RouteReason.NEAR_LOST, RouteReason.ROUTE_FAR_UNPROVABLE,
        // r5 H1 (§3.1): VOICE_CALL's far lost under IN_CALL (or with no managed call read) and never switched is today's end verdict (#416), never a route declaration.
        RouteReason.NOT_MANAGED, RouteReason.MODE_POINTS_HERE,
    )

    private fun forwardBlock(s: RouteState, i: RouteInputs): Step {
        if (i.managedCall != CallRead.UP) return Block(RouteReason.NOT_MANAGED)
        when (i.mode) {
            ModeKind.IN_COMMUNICATION -> {}
            ModeKind.UNKNOWN -> return Block(RouteReason.MODE_UNKNOWN)
            else -> return Block(RouteReason.MODE_POINTS_HERE)
        }
        if (!i.inCallSeenFirst && !i.voiceCommPlayerExists) return Block(RouteReason.NO_IN_CALL_BEFORE)
        if (i.appCallHeld) return Block(RouteReason.APP_CALL_HELD)
        when (i.mix) {
            MixAnswer.READY -> {}
            MixAnswer.NOT_ARMED -> return Block(RouteReason.MIX_NOT_ARMED)
            MixAnswer.TOO_LATE -> return Block(RouteReason.MIX_TOO_LATE)
            MixAnswer.UNAVAILABLE -> return Block(RouteReason.MIX_UNAVAILABLE)
            MixAnswer.RECORDER_OLD -> return Block(RouteReason.RECORDER_OLD)
            MixAnswer.USER_OFF -> return Block(RouteReason.USER_OFF)
            MixAnswer.UNKNOWN -> return Block(RouteReason.MIX_UNKNOWN)
        }
        if (!i.engineCanSwitch) return Block(RouteReason.ENGINE_CANNOT_SWITCH)
        // 7: the far evidence
        when (i.near) {
            NearKnowledge.RUNS_UNSUPPORTED -> return Block(RouteReason.ROUTE_RUNS_UNSUPPORTED)
            NearKnowledge.MIXED_OR_MONO -> return Block(RouteReason.ROUTE_FAR_UNPROVABLE)
            else -> {}
        }
        val lostFar = i.vcFarRunMs >= SwitchThresholds.LOST_FAR_MS || i.learnedFlip
        if (!lostFar) return Block(RouteReason.FAR_NOT_LOST)
        when (i.near) {
            NearKnowledge.NEAR_LOST -> return Block(RouteReason.NEAR_LOST)
            NearKnowledge.UNSURE, NearKnowledge.UNKNOWN -> return Block(RouteReason.NEAR_TEST_UNSURE)
            NearKnowledge.NEAR_TEST_NEEDED -> if (i.probe == ProbeState.NOT_RUN) return needProbe(s)
            else -> {}
        }
        // 8: the probe
        when (i.probe) {
            ProbeState.NOT_RUN -> return needProbe(s)
            ProbeState.HEARD -> {}
            ProbeState.SILENT -> return Block(RouteReason.PROBE_SILENT)
            ProbeState.UNAVAILABLE -> return Block(RouteReason.PROBE_UNAVAILABLE)
            ProbeState.APP_VC_PLAYER -> return Block(RouteReason.APP_VC_PLAYER)
            ProbeState.UNSAFE -> return Block(RouteReason.PROBE_UNSAFE)
        }
        if (i.near == NearKnowledge.NEAR_TEST_NEEDED) return Block(RouteReason.NEAR_TEST_UNSURE) // the probe came back but the test has no answer yet
        // 9: the cap
        if (s.switchesUsed > SwitchThresholds.MAX_SWITCHES - 2) return Block(RouteReason.CAP_SPENT)
        s.lastSwitchAtMs?.let { if (i.nowMs - it < SwitchThresholds.SWITCH_BACKOFF_MS) return Block(RouteReason.BACKOFF) }
        if (s.forwardBarredEpoch == i.modeEpoch) return Block(RouteReason.FAIL_SAME_MODE)
        return Go(RouteAction.SWITCH_SINK, if (i.learnedFlip && i.vcFarRunMs < SwitchThresholds.LOST_FAR_MS) RouteReason.LEARNED_FLIP else RouteReason.FAR_LOST_SWITCH)
    }

    private fun needProbe(s: RouteState): Step =
        if (s.probesUsed >= SwitchThresholds.MAX_PROBES) Block(RouteReason.MAX_PROBES) else Go(RouteAction.PROBE, RouteReason.PROBE_NEEDED)

    /** SINK selected. (c) a foreign player: the recorder already deselected; (b) lost for DECLARE_MS in any mode; (a) lost under IN_CALL. */
    private fun back(s: RouteState, i: RouteInputs): RouteDecision {
        if (i.foreignPlayerSeen) {
            // Whatever VOICE_CALL's far holds: zeros are honest, another person's voice is not. No back-off, no cap: this is privacy.
            return if (i.vcFarHasRecentSound) RouteDecision(RouteAction.SWITCH_VC_FAR, RouteReason.BACK_FOREIGN_PLAYER)
            else RouteDecision(RouteAction.DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.APP_VC_PLAYER)
        }
        if (i.managedCall != CallRead.UP) return stay(RouteReason.NOT_MANAGED)
        if (!i.engineCanSwitch) return stay(RouteReason.ENGINE_CANNOT_SWITCH)
        val inCall = i.mode == ModeKind.IN_CALL
        val lostA = inCall && i.sinkFarRunMs >= SwitchThresholds.LOST_FAR_MS
        val lostB = i.sinkFarRunMs >= SwitchThresholds.DECLARE_MS
        if (!lostA && !lostB) return stay(RouteReason.BACK_WAITING)
        if (!i.vcFarHasRecentSound) {
            return if (lostB) RouteDecision(RouteAction.DECLARE, RouteReason.CHOSEN_FAR_LOST) else stay(RouteReason.BACK_WAITING)
        }
        // the cap: a swap back may use the last switch (L3 kept it free)
        if (s.switchesUsed >= SwitchThresholds.MAX_SWITCHES) return if (lostB) RouteDecision(RouteAction.DECLARE, RouteReason.CAP_SPENT_FAR_ZERO) else stay(RouteReason.CAP_SPENT)
        s.lastSwitchAtMs?.let { if (i.nowMs - it < SwitchThresholds.SWITCH_BACKOFF_MS) return stay(RouteReason.BACKOFF) }
        return RouteDecision(RouteAction.SWITCH_VC_FAR, if (lostA) RouteReason.BACK_MODE_IN_CALL else RouteReason.BACK_CHOSEN_FAR_LOST)
    }
}
