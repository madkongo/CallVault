/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** What the observer knows about one change of the switch, as plain values. */
data class WdEvent(
    /** 1 = switched on, 0 = switched off. */
    val value: Int,
    /** CallVault wrote this value a moment ago (a ledger mark for it, pending or confirmed, in this boot). */
    val weJustSetIt: Boolean,
    val weJustTurnedItOn: Boolean = false,
    val wifi: WifiState = WifiState.UNKNOWN,
    val wifiJustLost: Boolean = false,
    val weJustRestartedAdbd: Boolean = false,
    val msSinceLastOn: Long? = null,
    val lastSeenOn: Boolean? = null,
    val autoBlockerOff: Boolean = false,
    val duringShutdown: Boolean = false,
    /** The last change was an ON by another tool a moment ago (Shizuku's start-up switches it on, connects, switches it off). */
    val followsThirdPartyOn: Boolean = false,
    /** The last ON was ours (the ledger's last change is an ON by OURS). Timing after another's ON never makes an off Android's. */
    val lastOnWasOurs: Boolean = false,
    /** The off came soon after the first unlock of this boot and the ON before it was ours in this boot (#463, [FirstUnlock]). */
    val nearFirstUnlock: Boolean = false,
)

/** [actor] made the change; [offCause] is the detailed cause of an OFF (null for an ON). */
data class WdVerdict(val actor: WdActor, val offCause: WirelessDebuggingOffCause?)

/**
 * Who changed the switch, by positive evidence only (BabApps #434, G04-A). "The user" is never what is left over when nothing else explains it:
 * it needs the screen on, unlocked, with Settings or the notification shade in front. Something that explains nothing is UNKNOWN, and
 * UNKNOWN is asked about, never acted on. A flip by Shizuku or another ADB tool is THIRD_PARTY: neither the user's nor ours.
 */
object WdAttribution {

    fun decide(event: WdEvent, evidence: WdEvidence): WdVerdict =
        if (event.value == 1) WdVerdict(decideOn(event, evidence), null)
        else {
            val cause = decideOff(event, evidence)
            WdVerdict(actorOf(cause), cause)
        }

    private fun decideOn(e: WdEvent, ev: WdEvidence): WdActor = when {
        e.weJustSetIt -> WdActor.OURS
        // Both a foreign tool and a person in Settings at once: nothing says which, so nothing is assumed.
        // A third party only when the probe POSITIVELY says the user was not at Settings: an unanswered probe is unknown, and unknown is asked about.
        ev.thirdParty == Probe.YES && ev.userSurface == Probe.NO -> WdActor.THIRD_PARTY
        ev.userSurface == Probe.YES && ev.thirdParty != Probe.YES -> WdActor.USER
        else -> WdActor.UNKNOWN
    }

    /** Android's own causes that the user in front of Settings at that moment turns into a question: the two could both be true. */
    private val ASKED_WHEN_USER_SEEN = setOf(
        WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, WirelessDebuggingOffCause.ANDROID_NO_WIFI, WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER,
        // Timing explanations (an off soon after an on, or after our own adbd restart): a person at Settings in that moment is as likely.
        WirelessDebuggingOffCause.ANDROID_REFUSED, WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON, WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF,
        WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART,
        // #463: a person at Settings right after unlocking is as likely as the phone's revert: probed, and asked about if seen.
        WirelessDebuggingOffCause.OEM_UNLOCK_REVERT,
    )

    /** The causes whose verdict must look at the user-in-front-of-Settings probe before it stands (and so are probed). */
    val PROBED_CAUSES: Set<WirelessDebuggingOffCause> = ASKED_WHEN_USER_SEEN + WirelessDebuggingOffCause.UNKNOWN

    private fun decideOff(e: WdEvent, ev: WdEvidence): WirelessDebuggingOffCause {
        val cause = causeOf(e, ev)
        // The pairing with another tool's on was the only third-party fact and the user was seen at Settings: nothing says which, so it is asked about.
        if (cause == WirelessDebuggingOffCause.USER && e.followsThirdPartyOn) return WirelessDebuggingOffCause.UNKNOWN
        // Android's explanation and the user at Settings at once: nothing says which, so it is asked about, never settled as Android's.
        return if (cause in ASKED_WHEN_USER_SEEN && ev.userSurface == Probe.YES) WirelessDebuggingOffCause.UNKNOWN else cause
    }

    private fun causeOf(e: WdEvent, ev: WdEvidence): WirelessDebuggingOffCause = WirelessDebuggingOffCause.of(
        weJustTurnedItOff = e.weJustSetIt,
        weJustTurnedItOn = e.weJustTurnedItOn,
        wifi = e.wifi,
        wifiJustLost = e.wifiJustLost,
        weJustRestartedAdbd = e.weJustRestartedAdbd,
        msSinceLastOn = e.msSinceLastOn,
        lastSeenOn = e.lastSeenOn,
        autoBlockerOff = e.autoBlockerOff,
        duringShutdown = e.duringShutdown,
        networkEvidence = ev.networkChange == Probe.YES,
        // The off that follows another tool's on counts only with the probe's word that nobody was at Settings: asked about otherwise.
        // Only with the probe's positive word that the user was not at Settings (an unanswered focus read is unknown, and unknown is asked about).
        thirdPartyEvidence = ev.thirdParty == Probe.YES || e.followsThirdPartyOn,
        userKnownAbsent = ev.userSurface == Probe.NO,
        lastOnWasOurs = e.lastOnWasOurs,
        nearFirstUnlock = e.nearFirstUnlock,
        userEvidence = ev.userSurface == Probe.YES,
    )

    fun actorOf(cause: WirelessDebuggingOffCause): WdActor = when (cause) {
        WirelessDebuggingOffCause.OURS -> WdActor.OURS
        WirelessDebuggingOffCause.ANDROID_REFUSED, WirelessDebuggingOffCause.ANDROID_NO_WIFI,
        WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED, WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON,
        WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER, WirelessDebuggingOffCause.ANDROID_SHUTDOWN,
        WirelessDebuggingOffCause.OEM_UNLOCK_REVERT -> WdActor.ANDROID
        // Another tool's reaction to our own adbd restart is a side effect of OURS: undoing it is undoing our own doing.
        WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART -> WdActor.OURS
        WirelessDebuggingOffCause.THIRD_PARTY -> WdActor.THIRD_PARTY
        WirelessDebuggingOffCause.USER -> WdActor.USER
        WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF, WirelessDebuggingOffCause.UNKNOWN -> WdActor.UNKNOWN
    }

    /** An ON moves the wish only when the user made it. Android, CallVault and other tools never do. */
    fun wishAfterOn(actor: WdActor, current: UserWdWish): UserWdWish = if (actor == WdActor.USER) UserWdWish.WANTS_ON else current

    /**
     * An OFF settled after its window. [pending] is what the observer concluded at the off (USER only with positive evidence, UNKNOWN when
     * nothing explained it); [settled] is the look after the network had settled. A settled "not Android's" keeps the observer's own word:
     * positive evidence of the user is WANTS_OFF, and nothing is ASKING (unless the user already said something).
     */
    fun wishAfterSettle(
        pending: WirelessDebuggingOffCause, settled: WirelessDebuggingSettledVerdict, current: UserWdWish, userSeenOverruled: Boolean = false,
    ): UserWdWish = when {
        // Positive evidence of the user, and then Android's explanation too: both could be true, so the user is asked, never overruled.
        settled != WirelessDebuggingSettledVerdict.USER ->
            if ((pending == WirelessDebuggingOffCause.USER || userSeenOverruled) && (current == UserWdWish.NONE || current == UserWdWish.WANTS_ON)) UserWdWish.ASKING else current
        pending == WirelessDebuggingOffCause.USER -> UserWdWish.WANTS_OFF
        current == UserWdWish.NONE || current == UserWdWish.WANTS_ON -> UserWdWish.ASKING
        else -> current
    }
}
