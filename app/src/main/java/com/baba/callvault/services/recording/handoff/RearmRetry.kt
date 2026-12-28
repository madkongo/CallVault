package com.baba.callvault.services.recording.handoff

import android.os.Binder
import android.os.IBinder
import com.baba.callvault.server.BinderDelivery.HandoffReply
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.ProofResult
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines

/** Host side. The Boolean startHandoff result alone cannot authorize another open. */
internal class RearmReport {
    val token = Binder()
    var previousSession = 0
    var replacementSession = 0
    var oldReleased = false
    var replacementReleased = false
    var reply = HandoffReply.UNKNOWN
    var deliveryAttempted = false

    /** Send diagnostic facts even without a reply. Only explicit rejection can enable a retry. */
    fun publish(prove: (Set<Int>) -> ProofResult) {
        var proven = false
        finish(prove) { _, _, clean -> proven = clean }
        com.baba.callvault.server.BinderDelivery.reportRelease(this, proven)
    }

    fun finish(prove: (Set<Int>) -> ProofResult, send: (IBinder, Boolean, Boolean) -> Unit) {
        val refused = reply == HandoffReply.REFUSED
        val clean = refused && oldReleased && replacementReleased &&
            previousSession > 0 && replacementSession > 0 &&
            prove(setOf(previousSession, replacementSession)) == ProofResult.Proven
        CaptureRecoveryLog.current.note("handoff replacement refused",
            "reply=$reply old released=$oldReleased replacement released=$replacementReleased release proven=$clean")
        if (refused) send(token, oldReleased, clean)
    }
}

/** One drain's synchronous ask. Only a rejected delivery can match a release report. */
internal class RearmRetry(val session: Long = -1L) {
    @Volatile private var rejected: IBinder? = null
    @Volatile private var release: Pair<Boolean, Boolean>? = null
    var retried = false
        private set

    fun rejected(token: IBinder) { rejected = token }
    fun report(token: IBinder, old: Boolean, proven: Boolean) {
        if (token === rejected) release = old to proven
    }

    fun run(
        used: Int, stopped: () -> Boolean, pause: (Long) -> Boolean,
        log: (SafeLine) -> Unit, ask: () -> Boolean,
    ): Boolean {
        fun attempt(): Boolean {
            rejected = null
            release = null
            if (ask()) return true
            val result = release
            log(if (result == null) SafeLine.of(MiscLines.HO_REARM_UNKNOWN)
                else SafeLine.of(MiscLines.HO_REARM_RELEASE, Arg.flag(result.first), Arg.flag(result.second)))
            return false
        }
        if (attempt()) return true
        if (release?.second != true || used >= HandoffEarlyEnd.MAX_REARMS || stopped()) return false
        if (!pause(HandoffEarlyEnd.REARM_BACKOFF_MS) || stopped()) return false
        retried = true
        return attempt()
    }
}

/** Reuse the existing short stop checks for both the burst backoff and the refusal retry. */
internal fun pauseRearm(pauseMs: Long, stopped: () -> Boolean): Boolean {
    val stepMs = 50L
    var waited = 0L
    while (waited < pauseMs) {
        if (stopped()) return false
        try {
            Thread.sleep(stepMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        waited += stepMs
    }
    return !stopped()
}
