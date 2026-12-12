/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.utils.safelog.SafeLine

/** A pairing clock that keeps everything it is given (round 2 of rf/g04-e2): the shared fake of the round-2 tests. */
internal class MemClock : PairingClock {
    var last: Long? = null
    var src: ClockSource? = null
    var mk = HopMarker(HopStage.NONE, 7)
    var tried = 0L
    var ineffective = 0
    var planned = 0L
    var noticed = 0L
    var offer = false
    var tries = 0
    var failed = 0
    var netSkipCount = 0
    var untrusted: String? = null
    var stuckToldFlag = false
    override fun lastKeyAuthWall() = last
    override fun setLastKeyAuth(wall: Long, source: ClockSource) { last = wall; src = source }
    override fun source() = src
    override fun marker() = mk
    override fun setMarker(marker: HopMarker) { mk = marker }
    override fun lastTryWall() = tried
    override fun setLastTryWall(wall: Long) { tried = wall }
    override fun ineffectiveHops() = ineffective
    override fun setIneffectiveHops(count: Int) { ineffective = count }
    override fun plannedAt() = planned
    override fun setPlannedAt(wall: Long) { planned = wall }
    override fun noticeFor() = noticed
    override fun setNoticeFor(last: Long) { noticed = last }
    override fun offerPending() = offer
    override fun setOfferPending(pending: Boolean) { offer = pending }
    override fun closeTries() = tries
    override fun setCloseTries(count: Int) { tries = count }
    override fun failedHops() = failed
    override fun setFailedHops(count: Int) { failed = count }
    override fun netSkips() = netSkipCount
    override fun setNetSkips(count: Int) { netSkipCount = count }
    override fun listenerStuckTold() = stuckToldFlag
    override fun setListenerStuckTold(told: Boolean) { stuckToldFlag = told }
    override fun untrustedRaw() = untrusted
    override fun setUntrustedRaw(raw: String?) { untrusted = raw }
}

/** Scripted phone steps. [nowMs] is a fake clock that only [pause] and the explicit costs move. */
internal open class ScriptSteps(val clock: PairingClock) : HopSteps {
    val calls = mutableListOf<String>()
    val said = mutableListOf<String>()
    var nowMs = 0L
    var vetoed = false
    var wdConnects = true
    var fire = FireResult.FIRED
    var listenerAfterMs = 1_000L
    var connectCostMs = 0L
    var foreign = false
    var truth = ArrayDeque<PairingRead>()
    var closes = ArrayDeque<CloseResult>()
    var recorder = ArrayDeque<RecorderState>()
    var stuckTold = 0
    var stuckCleared = 0
    var markerAtFire: HopMarker? = null
    var net = PairingNetworkTrust.Verdict.TRUSTED
    var netAsked = 0
    var netHash: String? = "net-a"
    override fun networkTrust(): PairingNetworkTrust.Verdict { netAsked++; calls += "net"; return net }
    override fun currentNetworkHash(): String? = netHash

    private fun call(n: String) { calls += n }
    override fun vetoed() = vetoed
    override fun elapsedMs() = nowMs
    override fun nowWall() = 1_000_000L + nowMs
    override fun bootCount() = 7
    override suspend fun pause(ms: Long) { nowMs += ms }
    override fun connectViaWirelessDebugging(): Boolean { call("wd"); return wdConnects }
    override fun fireTcpip(): FireResult { call("fire"); markerAtFire = clock.marker(); return fire }
    override fun connectLoopbackOnce(): Boolean { call("connect"); nowMs += connectCostMs; return nowMs >= listenerAfterMs }
    override fun recorderState(): RecorderState { call("recorder"); return recorder.removeFirstOrNull() ?: RecorderState.ALIVE }
    override fun readTruth(): PairingRead { call("read"); return truth.removeFirstOrNull() ?: PairingRead.Unreadable(PairingRead.Why.TIMED_OUT) }
    override fun closeUsb(): CloseResult { call("close"); return closes.removeFirstOrNull() ?: CloseResult.CLOSED }
    override fun awaitAdbdBack(): Boolean { call("adbd-back"); return true }
    override fun finishGate() { call("finish-gate") }
    override fun relaunchRecorder(): Relaunch { call("relaunch"); return Relaunch.Back(1) }
    override fun askRecovery() { call("ask-recovery") }
    override fun releaseWirelessDebugging() { call("release-wd") }
    override fun say(line: SafeLine) { said += line.render() }
    override fun foreignTcpListener(): Boolean = foreign
    override fun tellListenerStuck() { stuckTold++ }
    override fun clearListenerStuck() { stuckCleared++ }
}

/** The refresh's environment with the real policy and a settable world. */
internal class ScriptEnv(val clock: MemClock, var now: Long) : RefreshEnv {
    var limit = 7 * 24 * PairingRefreshPolicy.HOUR_MS
    var keepPaired = KeepPairedAnswer.KEEP_LIMIT
    var preConnectRead: PairingRead = PairingRead.Unreadable(PairingRead.Why.NO_CONNECTION)
    var closeIn = PairingClosePass.Inputs(
        modeActive = true, marker = HopMarker(HopStage.NONE, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
        adbdUp = true, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = 0L, nowWall = now,
    )
    val rearmed = mutableListOf<Long>()
    var cancelled = 0
    val noticeDeadlines = mutableListOf<Long>()
    val noticeExact = mutableListOf<Boolean>()
    val noticeKinds = mutableListOf<NoticeKind>()
    var undatedNotices = 0
    var wifi = true
    var gate = false
    var blockedIn = false
    var notOursIn = false
    var currentHash: String? = "net-a"
    var noticeCleared = 0
    val said = mutableListOf<String>()

    override fun inputs(trigger: Trigger, read: PairingRead?) = PairingRefreshPolicy.Inputs(
        modeActive = true, trigger = trigger, limitMs = limit, keepPaired = keepPaired, stayPairedWritten = false, pairingLost = false, read = read,
        ineffectiveHops = clock.ineffectiveHops(), lastKeyAuthWall = clock.lastKeyAuthWall(), nowWall = now, lastTryWall = clock.lastTryWall(),
        callBusy = false, gateRefuses = gate, wifiConnected = wifi, networkTrusted = true, blocked = blockedIn, wdOnNotOurs = notOursIn, wdUnknownNotOurs = false,
        failedHops = clock.failedHops(),
        networkKnownUntrusted = currentHash != null && currentHash in clock.untrustedNetworks(),
    )
    override fun closeInputs() = closeIn.copy(marker = clock.marker(), closeTries = clock.closeTries(), lastTryWall = clock.lastTryWall())
    override fun readTruth() = preConnectRead
    override fun nowWall() = now
    override fun effectiveLimitMs() = limit
    override fun rearmAt(wall: Long) { rearmed += wall; clock.planned = wall }
    override fun cancelAlarm() { cancelled++; clock.planned = 0L }
    override fun say(key: String, line: SafeLine) { said += key + "|" + line.render() }
    override fun postNotice(deadlineWall: Long, kind: NoticeKind) { noticeDeadlines += deadlineWall; noticeExact += (kind == NoticeKind.EXACT); noticeKinds += kind }
    override fun postUndatedNotice() { undatedNotices++ }
    override fun clearNotice() { noticeCleared++ }
}
