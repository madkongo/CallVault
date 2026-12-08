/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * The safety guard of an app call (BabApps #522, design §5): the user being heard on the call always wins over our recording.
 *
 * What counts as "the call app's capture silenced": the CURRENT call app's own captures ([uid] known, never another app's), counting only
 * captures that are not paused (`active != false`), and only when every one of them is silenced. A background capture silenced by Android's
 * app-op (WhatsApp's paused mic during a Telegram call, Motorola edge 70 fusion, AudioFlinger `no 10443 6846/ 10417 ... 48000 1 ... n`) is
 * never the call app, and a paused extra capture of the call app beside its live one does not count either.
 */
internal object CallAppCaptures {
    /** The captures that make up "the call app captures": its uid, not paused. */
    fun of(caps: List<VoipCallCandidates.RawCap>, uid: Int): List<VoipCallCandidates.RawCap> =
        if (uid < 0) emptyList() else caps.filter { it.uid == uid && it.active != false }

    /** True: the call app captures and all of its captures are silenced. False: one is not. Null: no uid, or it does not capture. */
    fun silenced(caps: List<VoipCallCandidates.RawCap>, uid: Int): Boolean? {
        val mine = of(caps, uid)
        if (mine.isEmpty()) return null
        if (mine.any { it.silenced == null }) return if (mine.any { it.silenced == false }) false else null
        return mine.all { it.silenced == true }
    }
}

/**
 * The guard's state: acts on the FIRST reading that shows the call app silenced while the user is not muted (no second confirmation: the
 * two-read wait of rc2 let the call stay cut), gives up when the re-opened capture silences it again, and never acts again after that.
 */
internal class CallAppGuard {
    enum class Step { NOTHING, ACT, GIVE_UP, THIRD_PARTY }
    private enum class Phase { NORMAL, REOPENED, GAVE_UP }

    @Volatile private var phase = Phase.NORMAL
    private var cycles = 0
    val isGivenUp: Boolean get() = phase == Phase.GAVE_UP

    /** [userMuted] null (unreadable) is treated as not muted: acting costs a short gap in our near side, not acting can leave the user cut. */
    @Synchronized
    fun onReading(callAppSilenced: Boolean?, userMuted: Boolean?, nearSilenced: Boolean? = null): Step {
        if (phase == Phase.GAVE_UP) return Step.NOTHING
        if (callAppSilenced == true && userMuted != true) {
            // Both silenced: a third party (a call waiting, an assistant) holds the mic. Releasing ours would not help and is not counted.
            if (nearSilenced == true) return Step.THIRD_PARTY
            if (phase == Phase.REOPENED || cycles >= MAX_CYCLES) { phase = Phase.GAVE_UP; return Step.GIVE_UP }
            cycles++
            return Step.ACT
        }
        if (callAppSilenced == false && phase == Phase.REOPENED) phase = Phase.NORMAL
        return Step.NOTHING
    }

    /** The ACT sequence ended with our near capture open again: the next silenced reading means it did not help. */
    @Synchronized fun reopened() { if (phase != Phase.GAVE_UP) phase = Phase.REOPENED }

    @Synchronized fun gaveUp() { phase = Phase.GAVE_UP }

    /** The act was cut short by a suspension or a stop: the cycle is not counted and the guard is back to NORMAL (GAVE_UP only comes with a real give-up). */
    @Synchronized fun abandoned() { if (phase != Phase.GAVE_UP) { phase = Phase.NORMAL; if (cycles > 0) cycles-- } }

    companion object {
        /** Release/re-open cycles one call may spend before the guard gives up for good. */
        const val MAX_CYCLES = 2
    }
}

/**
 * Reads the call app's captures from the audio service (in-process, bounded; no fork), logs what changed and runs the guard. Called from the
 * call's one worker thread (never the near feeder); only [soon] and [due] may come from other threads. A reading is due [PERIOD_MS] after the last one, or [SOON_MS] after a capture start or a list change ([soon]), so the
 * check that follows every re-take can never be skipped by a budget: it has none.
 */
internal class NearGuard(
    private val guard: CallAppGuard,
    private val readCaps: () -> List<VoipCallCandidates.RawCap>?,
    private val callUid: () -> Int,
    private val userMuted: () -> Boolean?,
    private val actions: Actions,
    /** The #523 lines (route, other captures, track snapshots) go here: a buffer of their own in production, so they never use the guard's slots. Null = [log]. */
    private val diag: ((SafeLine) -> Unit)? = null,
    /** Says that a cap was reached (once per cap). Null = a line through [diag]. */
    private val capped: ((A11yWord) -> Unit)? = null,
    /** BabApps #523: the call app's captures WITH their routed device, for ONE uid; bounded, null = unread. Asked only here, never by the gate or the identification. */
    private val callAppDevice: (Int) -> List<VoipCallCandidates.RawCap>? = { null },
    /** Why the last [readCaps] gave nothing (the bounded read's outcome), asked only after a null read and only to say it. Null = not told. */
    private val capsWhy: () -> A11yWord? = { null },
    /** Called just before each [readCaps], so a read that never produced its own reason cannot be told with an older one. */
    private val capsReadStart: () -> Unit = {},
    private val log: (SafeLine) -> Unit,
) {
    interface Actions {
        /** The user's mic mute turned on for the first time in this call, or the call is ending: take ONE bounded look at AudioFlinger's tracks (BabApps #523). Must not block. */
        fun trackSnapshot(moment: A11yWord) {}

        /** Releases our near capture at once. */
        fun releaseNear()

        /** Puts the list back (one attempt); true when ON is confirmed by the read-back. */
        fun reassert(): Boolean

        /** Opens our near capture again; true when it started. */
        fun reopen(): Boolean

        /** False when the capture is suspended or stopping: an act in progress is then abandoned, never turned into a give-up. */
        fun mayAct(): Boolean = true

        /** Said just before [giveUp] when a STEP failed ([A11yWord.REASSERT_FAILED], [A11yWord.REOPEN_FAILED]): that is not the phone ignoring the list. */
        fun noteFailure(word: A11yWord) {}

        /** The call app's capture appeared or changed source: the list must be checked before any re-take is allowed. */
        fun callAppChanged() {}

        /** The recording configuration changed since the last reading (any capture appeared, ended or changed its silenced/active flag, or our own near's silenced flag changed): cost-free hint that the accessibility list may have been rewritten (BabApps #545 S1-H3). */
        fun configChanged() {}

        /** Stops re-taking for this call and fails the recording, saying why ([uid] is the call app). */
        fun giveUp(uid: Int)
    }

    private val nextAtMs = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
    @Volatile private var lastCaps: List<VoipCallCandidates.RawCap>? = null
    @Volatile private var lastCapsAtMs = Long.MIN_VALUE

    /** The call's captures as the last reading saw them, for the feeder (no read of its own); null when none was read or it is older than [CACHE_MS]. */
    fun cachedCaps(nowMs: Long): List<VoipCallCandidates.RawCap>? = lastCaps.takeIf { lastCapsAtMs != Long.MIN_VALUE && nowMs - lastCapsAtMs <= CACHE_MS }

    private var seen: Map<Int, String> = emptyMap()
    private var lastNear: Boolean? = null
    private var lines = 0

    /** A capture start or a list change just happened: read again soon. */
    fun soon(nowMs: Long) {
        val at = nowMs + SOON_MS
        nextAtMs.updateAndGet { if (it == Long.MIN_VALUE || at < it) at else it }
    }

    fun due(nowMs: Long): Boolean = nextAtMs.get().let { it == Long.MIN_VALUE || nowMs >= it }

    /** The device our near record is routed to (BabApps #523): [type] is `AudioDeviceInfo.getType()`, [address] only read for a built-in mic. */
    data class NearRoute(val type: Int, val address: String?)

    /**
     * Runs one reading if due. [nearSilenced]: Android's flag on our own near record, [nearRoute]: the device it is routed to; both asked only when a
     * reading is due and logged when they change. Returns true when the guard acted.
     */
    fun tick(nowMs: Long, nearRoute: () -> NearRoute? = { null }, nearSilenced: () -> Boolean?): Boolean {
        if (!due(nowMs) || guard.isGivenUp) return false
        nextAtMs.set(nowMs + PERIOD_MS)
        val near = runCatching(nearSilenced).getOrNull()
        val muted = runCatching(userMuted).getOrNull()
        if (muted == true && !muteSnapshotTaken) { muteSnapshotTaken = true; runCatching { actions.trackSnapshot(A11yWord.FIRST_MUTE) } }
        if (nearSaid && near != lastNear) runCatching { actions.configChanged() }
        if (near != lastNear || !nearSaid) { lastNear = near; nearSaid = true; note(SafeLine.of(V.RT_A11Y_NEAR, Arg.code(A11yWord.tri(near)), Arg.ms(nowMs))) }
        if (routeReadAtMs == Long.MIN_VALUE || nowMs - routeReadAtMs >= ROUTE_PERIOD_MS) { routeReadAtMs = nowMs; noteRoute(runCatching(nearRoute).getOrNull(), nowMs) }
        runCatching(capsReadStart)
        val caps = readCaps()
        lastCaps = caps; lastCapsAtMs = nowMs
        if (caps == null) { totalUnread++; noteUnreadable(nowMs); return false } // unreadable is unknown: nothing changes
        noteConfigChange(caps)
        val uid = callUid().also { lastUid = it }
        if (uid < 0 && !uidSaid) { uidSaid = true; note(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.UID_UNKNOWN), Arg.uid(uid))) }
        val mine = CallAppCaptures.of(caps, uid)
        noteCallApp(mine, nowMs)
        noteCallAppRoute(uid, mine, nowMs)
        if (uid < 0) noteOthers(caps, nowMs) else seenOthers = emptyMap() // a stale list must not be diffed against once the call app is lost again
        return when (guard.onReading(CallAppCaptures.silenced(caps, uid), muted, near).also { noteThirdParty(it, uid) }) {
            CallAppGuard.Step.NOTHING, CallAppGuard.Step.THIRD_PARTY -> false
            CallAppGuard.Step.GIVE_UP -> { release(A11yWord.GUARD_RELEASED_NEAR, uid); actions.giveUp(uid); true }
            CallAppGuard.Step.ACT -> { act(uid, nowMs); true }
        }
    }

    private var lastCapsShape: Set<String>? = null

    /** The captures as a set of (uid, source, silenced, active): a change from the last reading is a recording-configuration change, told to [Actions.configChanged]. Order and repeats do not count. */
    private fun noteConfigChange(caps: List<VoipCallCandidates.RawCap>) {
        val shape = caps.mapTo(HashSet()) { "${it.uid}/${it.source}/${it.silenced}/${it.active}" }
        val before = lastCapsShape
        lastCapsShape = shape
        if (before != null && before != shape) runCatching { actions.configChanged() }
    }

    private fun act(uid: Int, nowMs: Long) {
        release(A11yWord.GUARD_RELEASED_NEAR, uid)
        val on = runCatching { actions.reassert() }.getOrDefault(false)
        if (!actions.mayAct()) return abandon()
        val reopened = on && runCatching { actions.reopen() }.getOrDefault(false)
        if (!actions.mayAct()) return abandon()
        if (reopened) {
            guard.reopened()
            soon(nowMs)
            log(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.GUARD_REOPENED), Arg.uid(uid)))
        } else {
            guard.gaveUp()
            actions.noteFailure(if (on) A11yWord.REOPEN_FAILED else A11yWord.REASSERT_FAILED)
            actions.giveUp(uid)
        }
    }

    private fun abandon() {
        guard.abandoned()
        log(SafeLine.of(V.RT_A11Y_ABANDONED))
    }

    private var nearSaid = false
    private var uidSaid = false
    private var thirdPartySaid = false
    private var unreadableAtMs = Long.MIN_VALUE
    private var lastUid = -1 // the call app's uid at the last reading that had one; only said, never acted on. Like every field here it is touched by tick() only, and tick() runs on the call's one worker thread
    @Volatile private var hiddenUnread = 0 // unreadable readings since the last line said it; [totalUnread] is the call's count
    @Volatile private var totalUnread = 0
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        /** The call app's captures could not be read: said with the uid last looked for, why, how many readings the gap hid since the last line and how many in all; at most once per [UNREADABLE_GAP_MS]. */
    private fun noteUnreadable(nowMs: Long) {
        if (unreadableAtMs != Long.MIN_VALUE && nowMs - unreadableAtMs < UNREADABLE_GAP_MS) { hiddenUnread++; return }
        val hidden = hiddenUnread
        hiddenUnread = 0
        unreadableAtMs = nowMs
        note(SafeLine.of(V.RT_A11Y_GUARD_READ, Arg.code(A11yWord.CAPS_UNREADABLE), Arg.uid(lastUid), Arg.code(runCatching(capsWhy).getOrNull() ?: A11yWord.CAPS_NO_VALUE), Arg.count(hidden), Arg.count(totalUnread)))
    }

    /**
     * The guard stops for this call: says, once and only when any reading was ever unreadable, how many were lost since the last [A11yWord.CAPS_UNREADABLE] line
     * and in all, so readings hidden after the last line show too. Log only; may come from the stopping thread.
     */
    fun finish() {
        if (totalUnread == 0 || !finished.compareAndSet(false, true)) return
        diagOut(SafeLine.of(V.RT_A11Y_GUARD_FINAL, Arg.code(A11yWord.CAPS_UNREADABLE), Arg.count(hiddenUnread), Arg.count(totalUnread)))
    }

    /** Both silenced: said once per episode. */
    private fun noteThirdParty(step: CallAppGuard.Step, uid: Int) {
        if (step == CallAppGuard.Step.THIRD_PARTY) {
            if (!thirdPartySaid) { thirdPartySaid = true; note(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.THIRD_PARTY), Arg.uid(uid))) }
        } else thirdPartySaid = false
    }

    private fun release(word: A11yWord, uid: Int) {
        runCatching { actions.releaseNear() }
        log(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(word), Arg.uid(uid)))
    }

    private var routeSaid = false
    private var lastRoute: NearRoute? = null
    private var routeLines = 0

    /** Our near record's routed device: said at the first reading that has one and again on each change (a lost route is said once), at most [MAX_ROUTE_LINES] a call. */
    private fun noteRoute(route: NearRoute?, nowMs: Long) {
        if (!routeSaid && route == null) return
        if (routeSaid && route == lastRoute) return
        routeSaid = true; lastRoute = route
        if (!roomForRoute()) return
        diagOut(SafeLine.of(V.RT_A11Y_NEAR_ROUTE, Arg.status(route?.type ?: -1), Arg.code(micWord(route?.type, route?.address)), Arg.ms(nowMs)))
    }

    private fun micWord(type: Int?, address: String?): A11yWord = if (type == TYPE_BUILTIN_MIC) A11yWord.micAddress(address) else A11yWord.MIC_NONE

    private val diagOut: (SafeLine) -> Unit get() = diag ?: log

    private fun said(word: A11yWord) { capped?.invoke(word) ?: diagOut(SafeLine.of(V.RT_A11Y_CAPPED, Arg.code(word))) }

    private fun roomForRoute(): Boolean {
        if (routeLines++ < MAX_ROUTE_LINES) return true
        if (routeLines == MAX_ROUTE_LINES + 1) said(A11yWord.CAP_ROUTE)
        return false
    }

    private val seenRoutes = HashMap<Int, String>()

    /** The call app's own routed device, from the same configuration list: said when it first shows and on each change (-1 = none or the platform does not tell). */
    private fun noteCallAppRoute(uid: Int, mine: List<VoipCallCandidates.RawCap>, nowMs: Long) {
        if (uid < 0 || mine.isEmpty()) return
        // The device read goes to audioserver: for the call app's uid only, at most every ROUTE_PERIOD_MS, and a failed read says nothing.
        if (callAppRouteReadAtMs != Long.MIN_VALUE && nowMs - callAppRouteReadAtMs < ROUTE_PERIOD_MS) return
        callAppRouteReadAtMs = nowMs
        val withDevice = runCatching { callAppDevice(uid) }.getOrNull() ?: return
        for (c in withDevice.filter { it.uid == uid }) {
            val key = "${c.deviceType}/${c.deviceAddress}"
            if (seenRoutes.put(c.uid, key) == key) continue
            if (!roomForRoute()) continue
            diagOut(SafeLine.of(V.RT_A11Y_CALLAPP_ROUTE, Arg.uid(c.uid), Arg.status(c.deviceType ?: -1), Arg.code(micWord(c.deviceType, c.deviceAddress)), Arg.ms(nowMs)))
        }
    }

    private var routeReadAtMs = Long.MIN_VALUE
    private var callAppRouteReadAtMs = Long.MIN_VALUE
    private var muteSnapshotTaken = false

    private var seenOthers: Map<Pair<Int, Int>, A11yWord> = emptyMap()
    private var otherLines = 0

    /**
     * The call app is not known (BabApps #523, matrix 5.2 item 8): every live capture of another app, once when it appears, when its silenced flag changes and
     * when it ends, so a report shows who held the mic when the guard could not name the call app. Keyed by uid AND source (an app's second track of another
     * source is its own entry, and the order of the list does not matter); paused captures and platform uids (below 10000, ours among them) are left out.
     * The lines have their own cap [MAX_OTHER_LINES] and buffer.
     */
    private fun noteOthers(caps: List<VoipCallCandidates.RawCap>, nowMs: Long) {
        val groups = caps.filter { it.uid >= APP_UID_START && it.active != false }.groupBy { it.uid to it.source }
        val now = groups.mapValues { (_, list) -> A11yWord.tri(silencedOf(list)) }
        for ((key, word) in now.entries.sortedBy { it.key.first * 1000L + it.key.second }) {
            val before = seenOthers[key]
            if (before == word) continue
            noteOther(if (before == null) A11yWord.APPEARED else A11yWord.CHANGED, key, word, activeWord(groups.getValue(key)), nowMs)
        }
        for ((key, _) in seenOthers) if (key !in now) noteOther(A11yWord.ENDED, key, A11yWord.NULL, A11yWord.NULL, nowMs)
        seenOthers = now
    }

    /** All silenced: true; one not silenced: false; otherwise unknown. */
    private fun silencedOf(list: List<VoipCallCandidates.RawCap>): Boolean? = when {
        list.any { it.silenced == false } -> false
        list.all { it.silenced == true } -> true
        else -> null
    }

    private fun activeWord(list: List<VoipCallCandidates.RawCap>): A11yWord = if (list.any { it.active == true }) A11yWord.TRUE else A11yWord.NULL

    private fun noteOther(word: A11yWord, key: Pair<Int, Int>, silenced: A11yWord, active: A11yWord, nowMs: Long) {
        if (otherLines++ >= MAX_OTHER_LINES) { if (otherLines == MAX_OTHER_LINES + 1) said(A11yWord.CAP_OTHER); return }
        diagOut(SafeLine.of(V.RT_A11Y_OTHER, Arg.code(word), Arg.uid(key.first), Arg.status(key.second), Arg.code(silenced), Arg.code(active), Arg.ms(nowMs)))
    }

    /** One line per change of the call app's captures (by uid and shape), at most [MAX_LINES] a call. */
    private fun noteCallApp(mine: List<VoipCallCandidates.RawCap>, nowMs: Long) {
        val now = mine.associate { it.uid to "${it.source}/${it.silenced}/${it.active}" }
        for (c in mine) {
            val before = seen[c.uid]
            val key = now.getValue(c.uid)
            if (before == key) continue
            val word = if (before == null) A11yWord.APPEARED else A11yWord.CHANGED
            note(SafeLine.of(V.RT_A11Y_CALLAPP, Arg.code(word), Arg.uid(c.uid), Arg.status(c.source), Arg.code(A11yWord.tri(c.silenced)), Arg.ms(nowMs)))
            // appeared or changed SOURCE (not just the silenced flag, which is the guard's own evidence and has its own re-assert)
            if (before == null || before.substringBefore('/') != key.substringBefore('/')) runCatching { actions.callAppChanged() }
        }
        for ((uid, key) in seen) if (uid !in now) note(SafeLine.of(V.RT_A11Y_CALLAPP, Arg.code(A11yWord.ENDED), Arg.uid(uid), Arg.status(key.substringBefore('/').toIntOrNull() ?: -1), Arg.code(A11yWord.NULL), Arg.ms(nowMs)))
        seen = now
    }

    private fun note(line: SafeLine) {
        if (lines++ < MAX_LINES) log(line)
        else if (lines == MAX_LINES + 1) said(A11yWord.CAP_GUARD)
    }

    companion object {
        const val PERIOD_MS = 1_000L
        const val CACHE_MS = 2_500L
        const val SOON_MS = 250L
        const val MAX_LINES = 40
        const val UNREADABLE_GAP_MS = 10_000L

        /** Own caps of the #523 lines, apart from [MAX_LINES], so the guard's own evidence is never crowded out. */
        const val MAX_OTHER_LINES = 12
        const val MAX_ROUTE_LINES = 12

        /** The routed device is read this often at most (an audioserver binder call on the list worker). */
        const val ROUTE_PERIOD_MS = 5_000L

        /** `AudioDeviceInfo.TYPE_BUILTIN_MIC`. */
        private const val TYPE_BUILTIN_MIC = 15

        /** The first uid Android gives an installed app (the same line as [OtherCaptures]). */
        private const val APP_UID_START = 10_000
    }
}
