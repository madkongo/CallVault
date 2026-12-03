/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines

internal val NONCE_FORMAT = Regex("[0-9a-f]{16,64}")

/** The fourth positional argument of a hand-over successor. */
internal const val HANDOVER_ARG = "ho"

/** What the recorder was started with: its APK, the provider authority, and the one-time nonce of a self-started successor. */
internal data class RecorderArgs(
    val apkPath: String, val authority: String, val nonce: String?,
    /** G04-D2: this successor replaces a STALE daemon after an install-over (argument 4 is the word `ho`). */
    val handover: Boolean = false,
    /** The stale daemon's pid (argument 5), only with [handover]; null when absent or not a positive number. */
    val stalePid: Int? = null,
) {
    companion object {
        /** `[apkPath, authority?, nonce?]`; null when there is no APK. A nonce that is not lower-case hex is dropped. */
        fun parse(args: Array<String>): RecorderArgs? {
            val apk = args.getOrNull(0) ?: return null
            return RecorderArgs(
                apkPath = apk,
                authority = args.getOrNull(1) ?: RecorderBinderProvider.AUTHORITY,
                nonce = args.getOrNull(2)?.takeIf { NONCE_FORMAT.matches(it) },
                handover = args.getOrNull(3) == HANDOVER_ARG,
                stalePid = if (args.getOrNull(3) == HANDOVER_ARG) args.getOrNull(4)?.toIntOrNull()?.takeIf { it > 0 } else null,
            )
        }
    }
}

/**
 * The recorder-side half of a self-respawn, which clears a microphone op that only a process ending clears, with no ADB
 * (GitHub #92): the recorder starts its successor the way the launcher starts a daemon, and the successor, on arriving,
 * ends the old one ([SuccessorArrival]).
 */
internal object SuccessorSpawn {
    private const val FQCN = "com.baba.callvault.server.RecorderServer"

    /** The launcher's `setsid sh -c 'CLASSPATH=<apk> exec app_process / <class> <apk>'`, with stdio to /dev/null. */
    private const val SCRIPT = "CLASSPATH=\"\$1\" exec app_process / $FQCN \"\$1\" \"\$2\" \"\$3\" >/dev/null 2>&1 </dev/null"

    const val STALE_APK_TEXT = "stale apk"

    /** True when [answer] (a respawnSuccessor reply) is the refusal for a recorder running an older apk. */
    fun isStaleApkRefusal(answer: String?): Boolean = answer != null && answer.startsWith("refused: $STALE_APK_TEXT")

    /** Why a successor must not be started now, or null when it may. */
    fun refusal(canRespawn: Boolean, busyReason: String?, ownApk: String, expectedApk: String?, nonce: String?): String? = when {
        !canRespawn -> "this recorder is not a standalone daemon"
        busyReason != null -> busyReason
        nonce == null || !NONCE_FORMAT.matches(nonce) -> "the nonce is not valid"
        expectedApk.isNullOrEmpty() -> "the app did not say which apk it runs"
        expectedApk != ownApk -> "$STALE_APK_TEXT: this recorder runs from $ownApk but the app is $expectedApk"
        else -> null
    }

    /** Values are positional arguments of the script, never part of it, so no path or nonce can inject a command. */
    fun command(apkPath: String, authority: String, nonce: String): List<String> =
        listOf("setsid", "sh", "-c", SCRIPT, "sh", apkPath, authority, nonce)

    private const val HANDOVER_SCRIPT = "CLASSPATH=\"\$1\" exec app_process / $FQCN \"\$1\" \"\$2\" \"\$3\" \"\$4\" \"\$5\" >/dev/null 2>&1 </dev/null"

    /**
     * The hand-over's command (G04-D2 §2.7, §2.10): the same, plus the two positional arguments `ho` and the stale daemon's pid, which the
     * successor's stay rule reads. Mic heal never passes them.
     */
    fun handoverCommand(installedApk: String, authority: String, nonce: String, stalePid: Int): List<String> =
        listOf("setsid", "sh", "-c", HANDOVER_SCRIPT, "sh", installedApk, authority, nonce, HANDOVER_ARG, stalePid.toString())
}

/**
 * The app-side record of the successors it asked for: a one-time nonce per KIND that expires.
 *
 * Two kinds (W5 G04-D2): [Kind.MIC_HEAL] (the stuck-microphone heal, today's) and [Kind.HANDOVER] (the sideload hand-over to the
 * installed APK). Each kind has its OWN slot, so one never overwrites, withdraws or consumes the other's. A nonce is consumed once,
 * and the kind it was asked for is what the arrival reads ([consumeKind], [peekKind]).
 */
internal class RespawnHandshake(private val nowMs: () -> Long = System::currentTimeMillis) {

    enum class Kind { MIC_HEAL, HANDOVER }

    /** What [expect] hands back: [cancel] with it withdraws only THIS ask, never a newer one of the same kind. */
    class Token internal constructor(val kind: Kind, internal val nonce: String)

    private class Slot(val nonce: String, val expiresAt: Long)

    private val slots = HashMap<Kind, Slot>()

    @Synchronized
    fun expect(nonce: String, kind: Kind = Kind.MIC_HEAL): Token {
        slots[kind] = Slot(nonce, nowMs() + EXPIRES_MS)
        return Token(kind, nonce)
    }

    /** Withdraws the MIC_HEAL ask (today's callers). True when one was pending. */
    @Synchronized
    fun cancel(): Boolean = cancel(Kind.MIC_HEAL)

    /** Withdraws the pending ask of [kind], whoever made it. True when one was pending. */
    @Synchronized
    fun cancel(kind: Kind): Boolean = slots.remove(kind) != null

    /** Withdraws [token]'s own ask, and only if that nonce is still the pending one (a newer ask of the kind stays). */
    @Synchronized
    fun cancel(token: Token): Boolean {
        val slot = slots[token.kind] ?: return false
        if (!sameNonce(slot.nonce, token.nonce)) return false
        slots.remove(token.kind)
        return true
    }

    @Synchronized
    fun isPending(kind: Kind): Boolean = slots[kind]?.let { nowMs() <= it.expiresAt } == true

    /** The kind [nonce] was asked for, if it is the pending one and has not expired. Uses nothing up: the trust judge asks before the provider consumes it. */
    @Synchronized
    fun peekKind(nonce: String?): Kind? = match(nonce)?.first

    /** True when [nonce] is a pending, unexpired one of any kind. */
    @Synchronized
    fun peek(nonce: String?): Boolean = peekKind(nonce) != null

    /** The kind, once, for the nonce that was expected and has not expired; null otherwise. A wrong nonce does not use an expectation up. */
    @Synchronized
    fun consumeKind(nonce: String?): Kind? {
        val kind = match(nonce)?.first ?: return null
        slots.remove(kind)
        return kind
    }

    /** True once, for a nonce that was expected (of any kind) and has not expired. */
    @Synchronized
    fun consume(nonce: String?): Boolean = consumeKind(nonce) != null

    private fun match(nonce: String?): Pair<Kind, Slot>? {
        if (nonce == null) return null
        val now = nowMs()
        for ((kind, slot) in slots) {
            if (now <= slot.expiresAt && sameNonce(slot.nonce, nonce)) return kind to slot
        }
        return null
    }

    private fun sameNonce(a: String, b: String) = java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        const val EXPIRES_MS = 60_000L
        val shared = RespawnHandshake()
    }
}

/**
 * What the provider does with a delivered binder that may be a successor's. A successor ends the old recorder BEFORE it
 * is armed: the VoIP capture policy lives in the recorder process and arming cannot be retried, so two recorders must
 * never both hold it. One that arrives while the old recorder records is refused.
 */
internal object SuccessorArrival {
    enum class Verdict { ORDINARY, ACCEPTED, REFUSED_BUSY, REFUSED_NONCE }

    /** Why a successor was sent away: a closed list, said by its words (BabApps #484 A2; the old text is each word's text). */
    enum class RefuseWhy(val word: SwitchLines) {
        NONCE_NOT_ASKED_FOR(SwitchLines.SW_RW_NONCE),
        CALL_SIGNAL_ACTIVE(SwitchLines.SW_RW_CALL_SIGNAL),
        RECORDING_RUNNING(SwitchLines.SW_RW_RECORDING),

        /** The recorder gave a busy answer that is none of ours (an older or foreign build): said as such, its text is not copied. */
        RECORDER_OWN_REASON(SwitchLines.SW_RW_RECORDER_OWN),

        /** A capture start is in progress: the swap never waits for it (W3-G13 §3.6). */
        START_IN_PROGRESS(SwitchLines.SW_RW_START_IN_PROGRESS),

        /** The old recorder could not be ended in time and is still alive: the successor must not run beside it. */
        OLD_NOT_ENDED(SwitchLines.SW_RW_OLD_NOT_ENDED),

        /** A hand-over successor arrived after the call was answered (or its phase could not be read): the swap never happens once OFFHOOK (G04-D2 §2.8). */
        CALL_ANSWERED(SwitchLines.SW_RW_CALL_ANSWERED),
    }

    /** Thrown by a `killOthers` that timed out while the old recorder still answers a ping. */
    class OldRecorderAlive : RuntimeException()

    /**
     * True while the old recorder is being ended and the successor armed. The old one's death arrives in the app at the
     * same time; it must not be taken for "the recorder died" (that fires the keep-alive's ADB relaunch, which could end
     * the successor). See [RecorderConnection.onBinderDied]. The "current binder is alive" guard there is NOT enough on its
     * own: the old death can land before the successor is stored, while the held binder is still the dead old one.
     */
    @Volatile
    var swapping: Boolean = false
        private set

    fun handle(
        nonce: String?,
        consume: (String?) -> Boolean,
        busyReason: () -> RefuseWhy?,
        killOthers: () -> Unit,
        arm: () -> Unit,
        refuse: (RefuseWhy) -> Unit,
        armFirst: Boolean = false,
        onBusyThrow: RefuseWhy? = null,
    ): Verdict {
        if (nonce == null) {
            arm()
            return Verdict.ORDINARY
        }
        // A nonce that was not consumed (withdrawn after a timeout, expired, the app restarted, an update in between) is a
        // successor nobody is waiting for. Arming it would put two recorders side by side: send it away.
        if (!consume(nonce)) {
            refuse(RefuseWhy.NONCE_NOT_ASKED_FOR)
            return Verdict.REFUSED_NONCE
        }
        // Flagged from the moment the nonce is consumed: a caller that times out meanwhile must see a swap in progress.
        swapping = true
        // W3-G13 §3.6: one try, no wait. A start in progress wins; this successor exits and the mic heal retries later.
        if (!SwapStartGate.tryBeginSwap()) {
            swapping = false
            refuse(RefuseWhy.START_IN_PROGRESS)
            return Verdict.REFUSED_BUSY
        }
        try {
            // Asked immediately before the kill, never earlier: a ring, an audio mode change or a handoff can begin at any
            // moment. Only a running recording makes the old recorder busy ([RecorderBusy]); the call signals do the rest.
            // A busy read that throws is [onBusyThrow] (a hand-over arrival: CALL_ANSWERED, never "free"); a mic-heal arrival keeps today's reading.
            val busy = runCatching(busyReason).getOrElse { onBusyThrow }
            if (busy != null) {
                refuse(busy)
                return Verdict.REFUSED_BUSY
            }
            // Production kills first, so two recorders never both hold the VoIP capture policy. The other order exists only
            // for a debug-build measurement of whether a call's far side survives an overlap (see [ArmFirst]).
            if (armFirst) { arm(); runCatching(killOthers) } else {
                // An old recorder that could not be ended in time and still answers must not be armed beside (it stays held; this successor exits).
                if (runCatching(killOthers).exceptionOrNull() is OldRecorderAlive) {
                    refuse(RefuseWhy.OLD_NOT_ENDED)
                    return Verdict.REFUSED_BUSY
                }
                arm()
            }
        } finally {
            SwapStartGate.endSwap()
            swapping = false
        }
        return Verdict.ACCEPTED
    }
}

/** Polls until [isArrived], for at most [timeoutMs]; the elapsed ms on arrival, null on timeout. */
internal object SuccessorWait {
    fun await(timeoutMs: Long, pollMs: Long, now: () -> Long, sleep: (Long) -> Unit, isArrived: () -> Boolean): Long? {
        val start = now()
        while (true) {
            if (isArrived()) return now() - start
            if (now() - start >= timeoutMs) return null
            sleep(pollMs)
        }
    }
}

/** What a successor does when the app did not take it: it must leave, never run beside the recorder it was to replace. */
internal object SuccessorExit {
    fun mustExit(nonce: String?, accepted: Boolean): Boolean = nonce != null && !accepted
}

/** After a respawn timed out: the nonce is withdrawn, then every other recorder (a late successor) is cleared. */
internal object TimedOutCleanup {
    fun run(cancel: () -> Boolean, killLateSuccessor: () -> Unit, awaitSwap: () -> Unit, log: (SafeLine) -> Unit) {
        val withdrew = runCatching(cancel).getOrDefault(false)
        if (withdrew) {
            // Nobody consumed the nonce, so a successor that turns up later is refused by the provider and exits; one already up
            // is cleared here.
            runCatching(killLateSuccessor)
            log(SafeLine.of(SwitchLines.SW_TC_WITHDRAWN))
        } else {
            // The provider already consumed the nonce and is between killing the old recorder and arming the successor:
            // killing now would leave no recorder at all. Wait for the swap (bounded by the caller) instead.
            runCatching(awaitSwap)
            log(SafeLine.of(SwitchLines.SW_TC_CONSUMED))
        }
    }
}

/**
 * Why a recorder must not be ended now or have its captures released; shared by the successor refusal and the in-place
 * release. Only a running recording counts: a held handoff record and the VoIP session slot both outlive their call (that is
 * the leak itself) and a record may be armed ahead of a call, so the recorder cannot tell live from finished. The app can,
 * from the call signals it checks before the release and again right before the kill.
 */
internal object RecorderBusy {
    const val DUMP_KEY = "recorder_busy"

    /** A takeover (G02-D2, M5) is busy in the same words as a recording: the app must not end or replace the recorder under it. */
    fun reason(isRecording: Boolean, takeoverBusy: Boolean = false): String? = if (isRecording || takeoverBusy) RECORDING_TEXT else null

    /** The text [reason] gives, which the app reads back from the dump as [SuccessorArrival.RefuseWhy.RECORDING_RUNNING]. */
    const val RECORDING_TEXT = "a recording is running"
}

/** The debug-only variant switch that arms the successor before the old recorder is killed; never honoured in a release build. */
internal object ArmFirst {
    @Volatile var requested: Boolean = false

    fun effective(isDebugBuild: Boolean, requested: Boolean): Boolean = isDebugBuild && requested
}

/**
 * Remembers which binder was armed as a successor, so that its death soon after is recognised as "armed but the successor is
 * gone" (its delivery reply was lost and it exited, or it crashed). The normal death handling then relaunches as for any
 * recorder; this only makes the case visible in the always-on log.
 */
internal class ArmedSuccessorWatch(private val nowMs: () -> Long = System::currentTimeMillis) {
    private var key: Any? = null
    private var armedAt = 0L

    @Synchronized
    fun armed(binderKey: Any) { key = binderKey; armedAt = nowMs() }

    /** True once, when [binderKey] is the armed successor and died within [WINDOW_MS] of being armed. */
    @Synchronized
    fun diedSoonAfterArm(binderKey: Any): Boolean {
        val match = key === binderKey && nowMs() - armedAt <= WINDOW_MS
        if (key === binderKey) key = null
        return match
    }

    companion object {
        const val WINDOW_MS = 60_000L
        val shared = ArmedSuccessorWatch()
    }
}

/**
 * The busy decision of a HANDOVER arrival, in order (W5 G04-D2 §2.8), asked right before the kill: the call phase first, then both
 * binders' busy reads (the held recorder if any, and the stale handle). No answer is busy, never free. Owner rule: the swap may proceed
 * while RINGING, never once OFFHOOK; only with the old recorder idle.
 */
internal object HandoverArrivalBusy {
    enum class Read { FREE, RECORDING, OTHER_REASON, UNREAD, ABSENT }

    fun reason(phase: CallPhase.Phase, held: Read, stale: Read): SuccessorArrival.RefuseWhy? {
        if (phase == CallPhase.Phase.ANSWERED) return SuccessorArrival.RefuseWhy.CALL_ANSWERED
        for (read in listOf(held, stale)) {
            when (read) {
                Read.RECORDING -> return SuccessorArrival.RefuseWhy.RECORDING_RUNNING
                Read.OTHER_REASON, Read.UNREAD -> return SuccessorArrival.RefuseWhy.RECORDER_OWN_REASON
                Read.FREE, Read.ABSENT -> Unit
            }
        }
        return null
    }

    /**
     * [reason] over lazily taken reads, with the phase read AGAIN after the busy reads (r2 L1): they can take up to 1 s, and a call answered in
     * that time must still stop the kill. An ANSWERED first read stops before any busy read.
     */
    fun reasonRechecked(phase: () -> CallPhase.Phase, held: () -> Read, stale: () -> Read): SuccessorArrival.RefuseWhy? {
        if (phase() == CallPhase.Phase.ANSWERED) return SuccessorArrival.RefuseWhy.CALL_ANSWERED
        reason(CallPhase.Phase.NONE, held(), stale())?.let { return it }
        return if (phase() == CallPhase.Phase.ANSWERED) SuccessorArrival.RefuseWhy.CALL_ANSWERED else null
    }

    /** One binder's busy dump as a read: blank is free, the recording text is recording, anything else is a reason of its own; null is unread. */
    fun readOf(dump: String?): Read = when {
        dump == null -> Read.UNREAD
        dump.isBlank() -> Read.FREE
        dump == RecorderBusy.RECORDING_TEXT -> Read.RECORDING
        else -> Read.OTHER_REASON
    }
}
