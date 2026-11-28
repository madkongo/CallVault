/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.AutoBlocker
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UnlockReapplyPolicy
import com.baba.callvault.integrations.adb.UserWdWish
import com.baba.callvault.integrations.adb.WdActor
import com.baba.callvault.integrations.adb.WdAsking
import com.baba.callvault.integrations.adb.WdLedger
import com.baba.callvault.integrations.adb.WifiIdentity
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.integrations.adb.Probe
import com.baba.callvault.integrations.adb.RecorderReach
import com.baba.callvault.integrations.adb.UnlockReapplyCount
import com.baba.callvault.integrations.adb.UnlockReapplyEvidence

/**
 * BabApps #463: puts Wireless debugging back after the phone's unlock revert ([UnlockReapplyPolicy]). Runs on the watch thread (a posted
 * Runnable, removed by the watch's stop); every input is read fresh right before the write, and the writer asks about a call once more inside.
 * Round 2: only with POSITIVE evidence that the user did not switch it off ([UnlockReapplyEvidence]); without it nothing is written, the wish
 * becomes ASKING and the user gets the notice with its one tap "Turn on". At most [UnlockReapplyPolicy.MAX_REAPPLIES] per boot, counted on disk
 * per boot ([UnlockReapplyCount]). Every step, and the evidence used, goes to the always-on timeline.
 */
internal class WdUnlockReapply(private val host: WdChangeHost) : Runnable, WdChangeHost by host {

    /** Our one re-apply of this boot was written: a later UNKNOWN off of the boot is the user's to confirm ([afterReapplyUnknownOff]). */
    val hasReapplied: Boolean get() = !UnlockReapplyPolicy.mayReapplyAfter(UnlockReapplyCount.get(applicationContext))

    /**
     * An UNKNOWN off after our re-apply (round 2, H1: only UNKNOWN; every known cause keeps its own branch): never put back. It goes through
     * the normal settle, which makes it ASKING and asks; this only says so in the always-on log.
     */
    fun afterReapplyUnknownOff() {
        TransportTimeline.event(applicationContext, "unlock revert: Wireless debugging went off again, and nothing explains it, after our one re-apply of this boot; not put back, the user is asked to confirm")
    }

    /** Why the question is asked: fixed words (also the ledger's reason), logged by name so the always-on line holds no free text. */
    private enum class AskWhy(val text: String) {
        REVERTED_AGAIN("the phone reverted Wireless debugging again after our one re-apply of this boot"),
        NO_POSITIVE_EVIDENCE("no positive evidence that the user did not switch it off"),
    }

    /** Why the settle's second look drops the question. */
    private enum class NotAskedBecause(val text: String) {
        WIFI_GONE("Wi-Fi is gone now, so Android's own off explains it"),
        CHANGED_AGAIN("the switch changed again since"),
        NO_LONGER_OFF("Wireless debugging no longer reads off"),
    }

    private val settleSeconds: Long = UnlockReapplyPolicy.SETTLE_MS / 1000
    private val maxReapplies: Int = UnlockReapplyPolicy.MAX_REAPPLIES

    /** Why the pending question will be asked, read by [askAfterSettle]. */
    @Volatile private var pendingAsk: AskWhy? = null

    /**
     * Round 3 (L1): the question waits the same [UnlockReapplyPolicy.SETTLE_MS] as the re-apply, then looks again. Android can write the off a
     * few ms before it reports Wi-Fi gone (C99): an off that was Wi-Fi's after all is not asked about.
     */
    internal val askAfterSettle = Runnable {
        val why = pendingAsk ?: return@Runnable
        pendingAsk = null
        if (wdWatch.stopped) return@Runnable
        val last = WdLedger.of(applicationContext).lastChange
        val stillTheRevert = last != null && last.value == 0 && last.by == WdActor.ANDROID && last.evidence == UnlockReapplyPolicy.LEDGER_EVIDENCE
        val reason: NotAskedBecause? = when {
            WifiState.of(applicationContext) != WifiState.CONNECTED -> NotAskedBecause.WIFI_GONE
            !stillTheRevert -> NotAskedBecause.CHANGED_AGAIN
            WirelessDebuggingReading.state(applicationContext) != com.baba.callvault.integrations.adb.WdState.OFF -> NotAskedBecause.NO_LONGER_OFF
            else -> null
        }
        if (reason != null) {
            TransportTimeline.event(applicationContext, "unlock revert: not asking the user after the settle: ${reason.name}")
            return@Runnable
        }
        askUser(why)
    }

    private fun askAfterTheSettle(why: AskWhy) {
        pendingAsk = why
        TransportTimeline.event(applicationContext, "unlock revert: ${why.name}; asking the user in $settleSeconds s if nothing explains it by then")
        wdWatch.removeCallbacks(askAfterSettle)
        if (!wdWatch.postDelayed(askAfterSettle, UnlockReapplyPolicy.SETTLE_MS)) {
            TransportTimeline.event(applicationContext, "unlock revert: the watch thread is stopped; not asking")
        }
    }

    /** No positive evidence, or the cap: the user decides. ASKING (from NONE or WANTS_ON) and the notice with its one tap "Turn on". */
    private fun askUser(why: AskWhy) {
        val ledger = WdLedger.of(applicationContext)
        val asked = ledger.setWishIf(UserWdWish.NONE, UserWdWish.ASKING, why.text) || ledger.setWishIf(UserWdWish.WANTS_ON, UserWdWish.ASKING, why.text)
        val wish: UserWdWish = ledger.wish
        TransportTimeline.event(applicationContext, "unlock revert: ${why.name}; not put back${if (asked) ", asking the user (one tap turns it back on)" else " (the wish is $wish, left as it is)"}")
        if (asked) WdAsking.askOnce(applicationContext, ledger, nobodyKnows = true)
    }

    /**
     * The observer judged an off as the unlock revert. [userSurface] is the probe's word at the off; [offAtWall] when it came. Schedule the
     * re-apply only with positive evidence and under the cap; otherwise ask.
     */
    fun onRevert(userSurface: Probe, offAtWall: Long) {
        val done: Int = UnlockReapplyCount.get(applicationContext)
        if (!UnlockReapplyPolicy.mayReapplyAfter(done)) {
            askAfterTheSettle(AskWhy.REVERTED_AGAIN)
            return
        }
        val decided = UnlockReapplyEvidence.decide(userSurface) { UnlockReapplyEvidence.usageLook(applicationContext, offAtWall) }
        val verdict: UnlockReapplyEvidence.Verdict = decided.first
        val usage: UnlockReapplyEvidence.Usage? = decided.second
        TransportTimeline.event(applicationContext, "unlock revert: evidence: ${verdict.name}${if (usage != null) " (${usage.name})" else ""}")
        if (!verdict.reapply) {
            askAfterTheSettle(AskWhy.NO_POSITIVE_EVIDENCE)
            return
        }
        TransportTimeline.event(applicationContext, "unlock revert: putting Wireless debugging back in $settleSeconds s if nothing stands against it (re-apply ${done + 1} of $maxReapplies)")
        wdWatch.removeCallbacks(this)
        if (!wdWatch.postDelayed(this, UnlockReapplyPolicy.SETTLE_MS)) {
            TransportTimeline.event(applicationContext, "unlock revert: the watch thread is stopped; not putting it back")
        }
    }

    override fun run() {
        if (wdWatch.stopped) return
        if (hasReapplied) {
            TransportTimeline.event(applicationContext, "unlock revert: not putting Wireless debugging back: the one re-apply of this boot was already made")
            return
        }
        val ledger = WdLedger.of(applicationContext)
        val last = ledger.lastChange
        val inputs = UnlockReapplyPolicy.Inputs(
            usesAdb = usesAdb(),
            wish = ledger.wish,
            refusalStands = refusalLatch.blocks(WifiIdentity.of(applicationContext), linkChanges.generation),
            autoBlocked = runCatching { AutoBlocker.isBlocking(applicationContext) }.getOrDefault(true),
            callInProgress = runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(applicationContext) }.getOrNull(),
            wifi = WifiState.of(applicationContext),
            wdNow = WirelessDebuggingReading.state(applicationContext),
            lastIsTheRevert = last != null && last.value == 0 && last.by == WdActor.ANDROID && last.evidence == UnlockReapplyPolicy.LEDGER_EVIDENCE,
        )
        val block: UnlockReapplyPolicy.Block? = UnlockReapplyPolicy.blockOf(inputs)
        if (block != null) {
            TransportTimeline.event(applicationContext, "unlock revert: not putting Wireless debugging back: ${block.name}")
            return
        }
        // Counted before the write, on disk for this boot: a crash or a recreated keep-alive never gets a second one.
        val n: Int = UnlockReapplyCount.increment(applicationContext)
        // Through the enable gate and the writer, which marks it as our own write and asks about a call again inside its lock.
        val ok: Boolean = AdbShell.enableWirelessDebugging(applicationContext)
        val wdNow: com.baba.callvault.integrations.adb.WdState = WirelessDebuggingReading.state(applicationContext)
        TransportTimeline.event(
            applicationContext,
            "unlock revert: re-apply $n of $maxReapplies: write ok=$ok; Wireless debugging now reads $wdNow",
        )
        // Bounded ping (round 2, L5), never the unbounded one on the watch thread.
        if (!ok) return
        val ping: RecorderReach.Ping = RecorderReach.ping()
        if (ping.alive) return
        TransportTimeline.event(applicationContext, "unlock revert: recorder ping: ${ping.name}")
        postToMain { maybeRewarm(force = true) }
    }
}
