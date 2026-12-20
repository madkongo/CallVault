/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */



package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.integrations.adb.LinkChangeAttribution
import com.baba.callvault.integrations.adb.OffAttribution
import com.baba.callvault.integrations.adb.OffMoment
import com.baba.callvault.integrations.adb.OwnAdbTraffic
import com.baba.callvault.integrations.adb.Probe
import com.baba.callvault.integrations.adb.RecorderWdEvidence
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdActor
import com.baba.callvault.integrations.adb.WdAttribution
import com.baba.callvault.integrations.adb.WdEvent
import com.baba.callvault.integrations.adb.WdEvidence
import com.baba.callvault.integrations.adb.WdLedger
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingShellRead
import com.baba.callvault.integrations.adb.WdOffVerdictLines
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WifiIdentity
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.integrations.adb.WirelessDebuggingOffCause
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.WirelessDebuggingSettledVerdict
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.diagnostics.RecorderLogMarkers
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import com.baba.callvault.utils.safelog.Arg

private const val TAG = RecorderLogMarkers.KEEP_ALIVE_TAG

/** Reacts to a change of the Wireless debugging switch (moved out of DaemonKeepAliveService, G04-A0). */
internal class WdChangeHandler(
    private val host: WdChangeHost,
    private val settler: WdOffSettler,
    private val unlockReapply: WdUnlockReapply = WdUnlockReapply(host),
) : WdChangeHost by host {

    private val arrival = WdChangeArrival()

    /** The observer calls this the moment a change notification arrives (R4-5); [handle] measures its windows from it. */
    fun noteArrival() = arrival.note(SystemClock.elapsedRealtime())

    /** Runs on the watch thread, never the main looper: it reads through the shell, commits and may wait. */
    fun handle(arrivedAtElapsedMs: Long = arrival.take(SystemClock.elapsedRealtime())) {
            // The off's own time, stamped when the notification arrived (R4-5); every window below is measured from it.
            val arrivedAtWallMs = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - arrivedAtElapsedMs)
            if (!usesAdb() || wdWatch.stopped) return
            // Any change makes the last shell answer stale: the next non-blocking read must not use it.
            WirelessDebuggingReading.forgetResolved()
            // While a recorder is alive, compare the two reads: a build that hides the switch is learnt as early as it can be.
            runCatching { WirelessDebuggingReading.learnRedaction(applicationContext) }
            // The shell's read where the app's own is redacted (QPR3): with only the hidden read, every off looked like an
            // off-while-already-off and the user's own off was never recorded (BabApps #407 review). No information (busy,
            // hung) is asked again, and changes nothing while it lasts.
            val wdState = WirelessDebuggingReading.stateWithRetry(applicationContext, attempts = 3, pauseMs = 700)
            if (wdWatch.stopped) return
            if (AutoBlocker.noteSwitchEvent(
                    isUsb = false, ownOnWriteRecent = AdbShell.didWeJustSetWirelessDebugging(enabled = true),
                    thisReadsOff = wdState == WdState.OFF, otherReadsOff = AdbShell.usbDebuggingState(applicationContext).isOff,
                )
            ) requestAutoBlockerCheck()
            if (wdState == WdState.UNKNOWN || wdState == WdState.NO_INFO) {
                // Nothing can say which way it went: no verdict, no flag changes. After every retry a "no answer" is the same as
                // a settled "unknown": the proof is dropped, unless the change is our own off.
                WirelessDebuggingReading.onChangeWithoutReading(applicationContext, wdState)
                // The change still moves everything that did not need the reading: a new port, the USB read, the recorder.
                com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()
                // A real switch change can make a connect service appear, read or not: a backed-off relaunch must not ignore it (#143).
                // No releaseHold here: with no value there is nobody to ask whether the change was ours.
                endBackoff(BackoffEnd.WD_SWITCH_CHANGED)
                UsbDebuggingShellRead.forget()
                syncShellUsbRead()
                postToMain {
                    updateNotification(isDaemonAlive())
                    // A launch writes nothing here: the enable gate is unproven, so it only connects over what is already up.
                    if (!isDaemonAlive()) maybeRewarm(force = true)
                }
                return
            }
            val nowOn = wdState == WdState.ON
            val previouslySeenOn = lastSeenWirelessDebuggingOn
            val msSinceLastOn = lastWirelessDebuggingOnAtMs.takeIf { it != 0L }?.let { arrivedAtElapsedMs - it }
            lastSeenWirelessDebuggingOn = nowOn
            if (nowOn) lastWirelessDebuggingOnAtMs = arrivedAtElapsedMs
            // A switch that CHANGED value gives adbd a new port, so a port search that failed may run again (#65). The same value
            // reported twice (or our own write seen again) is not a new session and resets nothing (N2-123).
            if (resetsPortSearch(previouslySeenOn, nowOn)) com.baba.callvault.integrations.adb.ConnectPortFinder.onWirelessDebuggingChanged()
            endBackoff(BackoffEnd.WD_SWITCH_CHANGED)
            // A change that is not ours settles who owns the switch after a stale join-toggle marker (review N2).
            if (!AdbShell.didWeJustSetWirelessDebugging(nowOn) && !AdbShell.isOwnJoinToggleInFlight(applicationContext)) com.baba.callvault.integrations.adb.JoinToggleMarker(applicationContext).releaseHold()
            // The value the observer read (the app's own read is redacted on A17 QPR3, #407).
            val on = nowOn
            TransportTimeline.event(applicationContext, SafeLine.of(if (on) WdLines.CH_SWITCH_CHANGED_ON else WdLines.CH_SWITCH_CHANGED_OFF))
            if (!on) com.baba.callvault.integrations.adb.UsbHoldsAdbdProbe.onWdOff(applicationContext, arrivedAtElapsedMs) // #681: does USB debugging hold adbd?
            // A switch change: what was read or proven described the old switches. On, the app's own read can no longer
            // tell USB debugging, so the recorder's must be fresh now, not at the next tick.
            UsbDebuggingShellRead.forget()
            if (usesAdb()) syncShellUsbRead()
            val ledger = WdLedger.of(applicationContext)
            if (on) {
                WirelessDebuggingReading.recordOff(applicationContext, nonUser = false) // on again: the next off starts unaccounted for
                wdWatch.removeCallbacks(settler)
                AdbShell.userOffPending.clear()
                val weSetIt = AdbShell.didWeJustSetWirelessDebugging(enabled = true)
                // The same on reported twice (the value written again, or seen again after a restart) is not a new change: nobody is asked who did it.
                // The ledger's value stands in only when this process has seen nothing yet, and only while the ledger still vouches for it.
                var repeat = !weSetIt && (previouslySeenOn == true || (previouslySeenOn == null && ledger.lastKnownValueThisBoot() == 1))
                // While the switch is held off for the user (or being asked about), a "repeat" on may be the user's own off-and-on whose off was never delivered:
                // the probe looks, and the user at Settings makes it the user's on (so the wish to keep it off does not outlive their own tap).
                val probedRead = if (repeat && ledger.wish.let { it == UserWdWish.WANTS_OFF || it == UserWdWish.ASKING }) onActor(false) else null
                if (probedRead?.actor == WdActor.USER) repeat = false
                // A repeat that is not our own write never makes the switch ours: it may be another tool's write of the same value.
                if (repeat && ledger.setOnOwnerIf(WdActor.OURS, WdActor.UNKNOWN)) {
                    TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_ON_NOT_OURS))
                }
                // Who switched it on, by positive evidence only. An on that is not ours is no longer "the user's": it clears nothing
                // (not the question, not the refusal, not the user's wish to have it off) unless the user is seen doing it.
                val read = if (repeat) null else probedRead ?: onActor(weSetIt)
                val actor = if (repeat) ledger.onOwner ?: WdActor.UNKNOWN else read!!.actor
                if (!repeat) {
                    ledger.recordChange(1, actor, "switched on")
                    val wish = WdAttribution.wishAfterOn(actor, ledger.wish)
                    if (wish != ledger.wish) ledger.setWish(wish, SafeLine.of(WdLines.WHY_SWITCHED_ON))
                    // On again, by someone who proves nothing: there is nothing left to hold, so the question ends (never as "the user wants it on").
                    // Only when the probe did NOT see a third party: a tool's on with the user probe unanswered is "unknown" too, and ending the question there would let the
                    // tool's later off lead to a write against a user who may have switched it off.
                    if (actor == WdActor.UNKNOWN && read?.evidence?.thirdParty != Probe.YES && ledger.endAskingBackToBefore(SafeLine.of(WdLines.WHY_CAME_BACK_ON))) {
                        runCatching { SilentFailureNotifier.clearWirelessDebuggingQuestion(applicationContext) }
                        TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_QUESTION_WITHDRAWN))
                    }
                    TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_ON_BY, Arg.code(actor), Arg.code(ledger.wish)))
                }
                postToMain { MicOpAutoHeal.onWayBackMayHaveAppeared(applicationContext, MicOpHealPolicy.Trigger.WIRELESS_DEBUGGING_ON) }
                val alive = isDaemonAlive()
                postToMain { updateNotification(alive) }
                // CallVault writes the switch on only from inside a launch or a revival that goes on to launch, so
                // a forced relaunch here would start a second one alongside it — and a relaunch that overruns drops
                // the ADB connection the first is using.
                if (weSetIt) return
                // Someone else's switch. If recording was paused waiting for it, resume now rather than at the next tick (connecting over an on writes nothing).
                if (!alive) postToMain { maybeRewarm(force = true) }
                if (actor == WdActor.USER && !repeat) {
                    runCatching { SilentFailureNotifier.clearWirelessDebuggingQuestion(applicationContext) }
                    // The user acted: a refusal remembered for this network no longer stands (audit #14).
                    if (refusalLatch.clear()) AppLogger.i(TAG, "Wireless debugging switched on by hand; the earlier refusal on this network no longer blocks retries")
                    AppLogger.i(TAG, "Wireless debugging switched on by hand; it is the user\'s to manage")
                } else if (!repeat) {
                    AppLogger.i(TAG, "Wireless debugging switched on by ${actor.name}; nothing is cleared and it is not undone by CallVault")
                }
                return
            }
            // Off. Only the user's own change may hold CallVault back — Android also writes it off, when it
            // refuses our write on an untrusted network and when Wi-Fi drops.
            val weTurnedItOff = AdbShell.didWeJustSetWirelessDebugging(enabled = false) || AdbShell.isOwnJoinToggleInFlight(applicationContext)
            val offEvent = WdEvent(
                value = 0,
                // While our own join toggle is in flight an off is ours, however late the shell read delivered it.
                weJustSetIt = weTurnedItOff,
                // Android's refusal only when the observer never saw our ON (it came and went before it was read) or the off is inside the revert window after it. An ON the
                // observer saw, and then an off seconds later, is the user's to explain, not a refusal.
                weJustTurnedItOn = AdbShell.didWeJustSetWirelessDebugging(enabled = true) &&
                    (previouslySeenOn != true || (msSinceLastOn != null && msSinceLastOn in 0 until WirelessDebuggingOffCause.ANDROID_REVERT_WINDOW_MS)),
                wifi = WifiState.of(applicationContext),
                wifiJustLost = wifiLostRecently(),
                // Our own logged restart command within the tight window, not just "an adbd restart some time ago" (the record is in-process; a process death asks).
                weJustRestartedAdbd = OwnAdbTraffic.restartCommandWithin(nowMs = arrivedAtWallMs),
                msSinceLastOn = msSinceLastOn,
                lastSeenOn = previouslySeenOn,
                // Samsung forces it off together with USB debugging; the user's own tap is not that (BabApps #418). On this watch thread.
                autoBlockerOff = AutoBlocker.explainsOff(applicationContext),
                // Some phones write it off while shutting down (BabApps #408): Android's, not the user's.
                duringShutdown = com.baba.callvault.integrations.adb.ShutdownWindow.isOpen(applicationContext),
                followsThirdPartyOn = followsThirdPartyOn(ledger),
                lastOnWasOurs = ledger.lastChange.let { it != null && it.value == 1 && it.by == WdActor.OURS },
                // #463: soon after the first unlock, and the ON before it is OUR on of THIS boot (the ledger still vouches for it).
                nearFirstUnlock = com.baba.callvault.integrations.adb.FirstUnlock.withinRevertWindow(arrivedAtElapsedMs) &&
                    ledger.lastKnownValueThisBoot() == 1 && ledger.lastChange.let { it != null && it.by == WdActor.OURS },
            )
            // Cheap facts first; the recorder is asked only for an off they leave unexplained (UNKNOWN).
            var evidence = WdEvidence.ABSENT
            var verdict = WdAttribution.decide(offEvent, evidence)
            if (verdict.offCause in WdAttribution.PROBED_CAUSES) {
                // Judging: nothing writes the switch while the probe runs, and the hold is dropped below for any verdict that does not settle.
                AdbShell.userOffPending.start()
                evidence = readEvidence()
                verdict = WdAttribution.decide(offEvent, evidence)
            }
            val offCause = verdict.offCause ?: WirelessDebuggingOffCause.UNKNOWN
            WdOffVerdictLines.offVerdict(offCause, msSinceLastOn, previouslySeenOn, WifiState.of(applicationContext), wifiLostRecently(), evidence)
                .let { l -> AdbShell.decision(applicationContext, l.site, l.key, l.text) }
            ledger.recordChange(0, verdict.actor, "off, ${offCause.name}")
            // Only an off that Android or CallVault explains may be switched on again by the restore rules and the shutdown hook.
            WirelessDebuggingReading.recordOff(applicationContext, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(offCause))
            // Round 2 (H1): ONLY an UNKNOWN off after our re-apply is the #463 user rule (it goes through the normal settle, which asks); every
            // known cause (Wi-Fi, network, shutdown, Auto Blocker, another tool, Android) keeps its own handling, as before G04-B.
            if (offCause == WirelessDebuggingOffCause.UNKNOWN && unlockReapply.hasReapplied) unlockReapply.afterReapplyUnknownOff()
            when (offCause) {
                WirelessDebuggingOffCause.OURS -> Unit
                WirelessDebuggingOffCause.ANDROID_REVERTED_AN_ON -> {
                    AppLogger.i(TAG, "Wireless debugging went off within ${WirelessDebuggingOffCause.ANDROID_REVERT_WINDOW_MS} ms of being switched on; Android reverting it, not the user's choice")
                }
                // #463: the phone undid OUR boot-time on at the first unlock. Android's, the wish is unchanged; put back by the re-apply rules.
                WirelessDebuggingOffCause.OEM_UNLOCK_REVERT -> {
                    val firstUnlock: com.baba.callvault.integrations.adb.FirstUnlock.Known = com.baba.callvault.integrations.adb.FirstUnlock.known()
                    val secondsSinceUnlock: Long = com.baba.callvault.integrations.adb.FirstUnlock.secondsSince(SystemClock.elapsedRealtime())
                    TransportTimeline.event(
                        applicationContext,
                        SafeLine.of(WdLines.CH_UNLOCK_REVERT, Arg.code(firstUnlock), Arg.seconds(secondsSinceUnlock)),
                    )
                    unlockReapply.onRevert(evidence.userSurface, System.currentTimeMillis())
                }
                WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF ->
                    AppLogger.i(TAG, "Wireless debugging off event while the last value seen was already off; nobody was at Settings (probe said so), an on-off pair, not a user action")
                WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART ->
                    AppLogger.i(TAG, "Wireless debugging went off just after CallVault restarted adbd (another app, such as Shizuku, reacting); not the user's")
                WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED ->
                    AppLogger.i(TAG, "Wireless debugging went off as the phone left a Wi-Fi network; Android's doing, not the user's")
                WirelessDebuggingOffCause.ANDROID_REFUSED ->
                    AppLogger.i(TAG, "Android switched Wireless debugging off right after we turned it on (network not trusted)")
                WirelessDebuggingOffCause.ANDROID_NO_WIFI ->
                    AppLogger.i(TAG, "Wireless debugging went off with Wi-Fi; Android's doing, not the user's")
                WirelessDebuggingOffCause.ANDROID_SHUTDOWN ->
                    TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_OFF_SHUTDOWN))
                WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER ->
                    TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_OFF_AUTO_BLOCKER))
                WirelessDebuggingOffCause.THIRD_PARTY ->
                    TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_OFF_THIRD_PARTY))
                // USER is positive evidence of a tap; UNKNOWN is an off nothing explains. Both wait for the network to settle, and only
                // then is the user's wish touched: USER becomes "wants it off", UNKNOWN becomes a question (BabApps #434).
                WirelessDebuggingOffCause.USER, WirelessDebuggingOffCause.UNKNOWN -> {
                    // With no location permission BSSID reads as hidden, so identity is the network handle alone; a mesh
                    // roam keeps it. The settle step therefore also asks [linkChanges] for a link change near the off (audit #10).
                    // C99 (OP9): Android can write the switch off a few ms before Wi-Fi is reported gone, which reads
                    // exactly like a tap. So no verdict now: look again once the network has settled, and only then
                    // attribute it to the user (Wi-Fi never dropped, same network). One decision, so it cannot flip.
                    val offAtMs = arrivedAtElapsedMs
                    // A fresh read, not a remembered one, which can be older than the flap that caused this off.
                    settler.pendingOffCause = offCause
                    settler.pendingUserSeen = evidence.userSurface == com.baba.callvault.integrations.adb.Probe.YES
                    settler.pendingNetworkLine = evidence.networkChange == com.baba.callvault.integrations.adb.Probe.YES
                    settler.pendingOffWifiIdentity = WifiIdentity.of(applicationContext)
                    settler.pendingOffMoment = OffMoment(
                        atMs = offAtMs,
                        screenOffOrLocked = isScreenOffOrLocked(),
                    )
                    AdbShell.userOffPending.start()
                    AppLogger.i(TAG, "Wireless debugging off with Wi-Fi up ($offCause); waiting ${WirelessDebuggingSettledVerdict.SETTLE_WINDOW_MS} ms before judging it")
                    // Nothing could look at the time of the off: the first recorder that comes up looks back (WdRetroLook).
                    if (offCause == WirelessDebuggingOffCause.UNKNOWN && evidence.isAbsent) ledger.holdForRetroEvidence(offAtMs)
                    wdWatch.removeCallbacks(settler)
                    wdWatch.postDelayed(settler, WirelessDebuggingSettledVerdict.SETTLE_WINDOW_MS)
                }
            }
            if (offCause != WirelessDebuggingOffCause.USER && offCause != WirelessDebuggingOffCause.UNKNOWN) AdbShell.userOffPending.clear()
            postToMain { updateNotification(isDaemonAlive()) }
    }

    /** Who switched it on and what the probe saw (null evidence = no look was needed: our own write). */
    private class ActorRead(val actor: WdActor, val evidence: WdEvidence?)

    /** Who switched it on, from positive evidence (the recorder's look), when it is not our own write. */
    private fun onActor(weSetIt: Boolean): ActorRead {
        if (weSetIt) return ActorRead(WdActor.OURS, null)
        val event = WdEvent(value = 1, weJustSetIt = false)
        val evidence = readEvidence()
        return ActorRead(WdAttribution.decide(event, evidence).actor, evidence)
    }

    /** The recorder's look at this moment; never throws, and says why when it cannot look (a word, no numbers). */
    private fun readEvidence(): WdEvidence {
        val evidence = try {
            RecorderWdEvidence.read(applicationContext, System.currentTimeMillis(), screenAsleepKnown())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt() // the caller's own cancellation still stands
            WdEvidence.ABSENT
        } catch (e: Exception) {
            WdEvidence.ABSENT
        }
        if (evidence.isAbsent) {
            TransportTimeline.event(applicationContext, SafeLine.of(WdLines.CH_PROBE_UNAVAILABLE, Arg.line(unavailableWord(RecorderWdEvidence.lastUnavailableReason))))
        }
        return evidence
    }

    /** The last change was an ON by another tool a moment ago: the likeliest writer of this OFF (a Shizuku start-up that switches Wireless debugging on, connects, then off). */
    private fun followsThirdPartyOn(ledger: WdLedger): Boolean {
        val c = ledger.lastChange ?: return false
        val ageMs = SystemClock.elapsedRealtime() - c.atElapsed
        return c.value == 1 && c.by == WdActor.THIRD_PARTY && ageMs in 0..THIRD_PARTY_PAIR_MS
    }

    internal companion object {
        /** True when the value read differs from the last one read, or nothing was read before: only then is it a new session. */
        fun resetsPortSearch(previouslySeenOn: Boolean?, nowOn: Boolean): Boolean = previouslySeenOn != nowOn

        /** An off this soon after another tool's on is that tool's own: the probes' own window. A slower pairing needs evidence, not time. */
        private const val THIRD_PARTY_PAIR_MS = 15_000L
    }
}

/** The recorder's words for why its evidence read had no answer (a closed set, from RecorderWdEvidence), as a typed word; `null` is no answer. */
private fun unavailableWord(reason: String?): SafeLine = SafeLine.of(
    when (reason) {
        null -> WdLines.CH_UNAVAIL_NO_ANSWER
        "no recorder" -> WdLines.CH_UNAVAIL_NO_RECORDER
        "older recorder or no answer" -> WdLines.CH_UNAVAIL_OLDER_OR_NO_ANSWER
        "recorder died" -> WdLines.CH_UNAVAIL_DIED
        "older recorder" -> WdLines.CH_UNAVAIL_OLDER
        "timed out" -> WdLines.CH_UNAVAIL_TIMED_OUT
        else -> WdLines.WORD_UNRECOGNISED
    },
)
