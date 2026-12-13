/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/**
 * One condition a run may need (BabApps #597, design r2 §3.2). A run that goes foreground carries no WorkManager constraint, so
 * it holds its own conditions: [RunConditions] decides from events whether each one still holds. The network ones are exclusive.
 */
enum class ConditionNeed(val isNetwork: Boolean) {
    CHARGING(false),
    BATTERY_NOT_LOW(false),
    STORAGE_NOT_LOW(false),
    CONNECTED(true),
    NOT_ROAMING(true),
    UNMETERED(true),
}

/** What one run needs. At most one network need, as a WorkManager request has at most one network type. */
data class RunNeeds(val needs: Set<ConditionNeed>) {
    init {
        require(needs.count { it.isNetwork } <= 1) { "a run needs at most one network condition" }
    }

    val network: ConditionNeed? get() = needs.firstOrNull { it.isNetwork }
    val hasBroadcastNeed: Boolean get() = needs.any { !it.isNetwork }
    val isEmpty: Boolean get() = needs.isEmpty()
}

/** The default network's capabilities, as far as the table reads them (`NetworkCapabilities`, read by [ConditionReads]). */
data class NetCaps(val internet: Boolean, val validated: Boolean, val notMetered: Boolean, val notRoaming: Boolean)

/** One input of the state machine. */
sealed interface ConditionEvent {
    /** A battery or storage broadcast, already mapped to its need ([ConditionReads.fromAction]). */
    data class Broadcast(val need: ConditionNeed, val met: Boolean) : ConditionEvent

    /** `onCapabilitiesChanged` of the default network: the callback only reports the default, so [network] becomes it. */
    data class NetCapsChanged(val network: Long, val caps: NetCaps) : ConditionEvent

    data class NetLost(val network: Long) : ConditionEvent

    /** `onBlockedStatusChanged` (delta C17): a blocked default (Doze, Data Saver) is a lost network to the run. */
    data class NetBlocked(val network: Long, val blocked: Boolean) : ConditionEvent

    /**
     * A read (the one at the start, or a 10 s re-read). It is applied only to needs that have had no event yet (r2 §3.1): an
     * event that arrived before the read was applied wins. [met] holds the non-network needs that were read; a need left out
     * keeps what it had. [net] null: the network was not read.
     */
    data class Read(val met: Map<ConditionNeed, Boolean>, val net: NetRead?) : ConditionEvent

    /** The start check passed: from now on a loss is latched. */
    data object Arm : ConditionEvent

    /** The grace timer fired: the latest state decides, never a fresh read (r2 §3.2). */
    data object Tick : ConditionEvent
}

/** The network as a read saw it. */
sealed interface NetRead {
    /** [handle] null: no default network. */
    data class Seen(val handle: Long?, val caps: NetCaps?) : NetRead

    /** The read threw: it counts as met, and only events decide (r2 §3.2 last bullet). */
    data object Unreadable : NetRead
}

/** The network part of the state. [known]: a read or an event has set it. */
data class NetState(
    val known: Boolean = false,
    val default: Long? = null,
    val caps: NetCaps? = null,
    val blocked: Boolean = false,
    val assumedMet: Boolean = false,
    val byEvent: Boolean = false,
    val graceSince: Long? = null,
)

/** The whole state of one run's conditions; immutable, replaced by [RunConditions.reduce]. */
data class ConditionState(
    val needs: RunNeeds,
    val met: Map<ConditionNeed, Boolean> = emptyMap(),
    val byEvent: Set<ConditionNeed> = emptySet(),
    val net: NetState = NetState(),
    val armed: Boolean = false,
    val lost: ConditionNeed? = null,
    val lostAt: Long? = null,
)

/** How one need stands now. GRACE: unmet, but within (or waiting on) its 3 s grace. */
enum class NeedStatus { MET, GRACE, LOST, UNKNOWN }

/**
 * The per-need table and the event state machine (BabApps #597, design r2 §3.1-§3.2, delta C17). Pure: no Android call, no
 * clock of its own (every call takes `now`, elapsed milliseconds), so a test feeds events in any order.
 *
 * - Charging, battery and storage are set from the event's action, never from a sticky re-read; a read fills only a need that
 *   has had no event.
 * - The network follows the DEFAULT network only: a loss or a blocked status of any other network is ignored.
 * - CONNECTED takes the 3 s grace for every loss. NOT_ROAMING and UNMETERED take it only when there is no usable network (none,
 *   blocked, or no INTERNET); a default that is present and roaming or metered is lost at once.
 * - A loss is latched once, after [ConditionEvent.Arm]; the first one wins.
 */
object RunConditions {

    const val GRACE_MS = 3_000L

    fun initial(needs: RunNeeds): ConditionState = ConditionState(needs)

    fun reduce(state: ConditionState, event: ConditionEvent, now: Long): ConditionState {
        val applied = apply(state, event)
        val graced = withGrace(applied, now)
        return latch(graced, now)
    }

    fun status(state: ConditionState, need: ConditionNeed): NeedStatus =
        if (need.isNetwork) networkStatus(need, state.net) else when (state.met[need]) {
            true -> NeedStatus.MET
            false -> NeedStatus.LOST
            null -> NeedStatus.UNKNOWN
        }

    /** The first need that is not met right after the start read (r2 §3.4: no trusted start, a grace counts as unmet), or null. */
    fun unmetAtStart(state: ConditionState): ConditionNeed? =
        ConditionNeed.entries.firstOrNull { it in state.needs.needs && status(state, it) != NeedStatus.MET }

    /** When the running grace ends, or null when none runs (or a loss is already latched). */
    fun graceDeadline(state: ConditionState): Long? =
        state.net.graceSince?.takeIf { state.armed && state.lost == null }?.plus(GRACE_MS)

    private fun apply(state: ConditionState, event: ConditionEvent): ConditionState = when (event) {
        is ConditionEvent.Broadcast -> if (event.need !in state.needs.needs) state else state.copy(
            met = state.met + (event.need to event.met),
            byEvent = state.byEvent + event.need,
        )
        is ConditionEvent.NetCapsChanged -> state.copy(
            net = state.net.copy(
                known = true,
                default = event.network,
                caps = event.caps,
                blocked = state.net.blocked && state.net.default == event.network,
                assumedMet = false,
                byEvent = true,
            ),
        )
        is ConditionEvent.NetLost -> if (event.network != state.net.default) state else state.copy(
            net = state.net.copy(known = true, default = null, caps = null, blocked = false, assumedMet = false, byEvent = true),
        )
        is ConditionEvent.NetBlocked -> if (event.network != state.net.default) state else state.copy(
            net = state.net.copy(blocked = event.blocked, byEvent = true),
        )
        is ConditionEvent.Read -> applyRead(state, event)
        ConditionEvent.Arm -> state.copy(armed = true)
        ConditionEvent.Tick -> state
    }

    private fun applyRead(state: ConditionState, read: ConditionEvent.Read): ConditionState {
        val fresh = read.met.filterKeys { it in state.needs.needs && it !in state.byEvent }
        val net = when (val n = read.net) {
            null -> state.net
            else -> if (state.net.byEvent) state.net else when (n) {
                is NetRead.Seen -> state.net.copy(known = true, default = n.handle, caps = n.caps, blocked = false, assumedMet = false)
                NetRead.Unreadable -> state.net.copy(known = true, assumedMet = true)
            }
        }
        return state.copy(met = state.met + fresh, net = net)
    }

    private fun withGrace(state: ConditionState, now: Long): ConditionState {
        val need = state.needs.network ?: return state
        val graceSince = if (networkStatus(need, state.net) == NeedStatus.GRACE) state.net.graceSince ?: now else null
        return if (graceSince == state.net.graceSince) state else state.copy(net = state.net.copy(graceSince = graceSince))
    }

    private fun latch(state: ConditionState, now: Long): ConditionState {
        if (!state.armed || state.lost != null) return state
        val lost = ConditionNeed.entries.firstOrNull { need ->
            need in state.needs.needs && when (status(state, need)) {
                NeedStatus.LOST -> true
                NeedStatus.GRACE -> state.net.graceSince?.let { now - it >= GRACE_MS } == true
                NeedStatus.MET, NeedStatus.UNKNOWN -> false
            }
        } ?: return state
        return state.copy(lost = lost, lostAt = now)
    }

    private fun networkStatus(need: ConditionNeed, net: NetState): NeedStatus {
        if (!net.known) return NeedStatus.UNKNOWN
        if (net.assumedMet) return NeedStatus.MET
        val caps = net.caps
        if (caps == null || net.blocked || !caps.internet) return NeedStatus.GRACE
        return when (need) {
            // VALIDATED can drop during revalidation and a hand-over: the grace covers it.
            ConditionNeed.CONNECTED -> if (caps.validated) NeedStatus.MET else NeedStatus.GRACE
            ConditionNeed.NOT_ROAMING -> if (caps.notRoaming) NeedStatus.MET else NeedStatus.LOST
            // No VALIDATED, as WorkManager's NetworkUnmeteredController; a metered default never rides on for 3 s.
            ConditionNeed.UNMETERED -> if (caps.notMetered) NeedStatus.MET else NeedStatus.LOST
            else -> error("not a network need: $need")
        }
    }
}
