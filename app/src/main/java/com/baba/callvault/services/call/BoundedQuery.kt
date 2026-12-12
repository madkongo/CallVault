/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.os.CancellationSignal
import android.os.OperationCanceledException
import com.baba.callvault.ProcessScope
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A content-provider query with a bound (N2-019 r3, LEFT-3): the query gets a [CancellationSignal] that is cancelled after [within]'s timeout by a
 * timer on the process scope (no thread of its own). Our own cancellation, and only that, is reported as [TimedOut] with the provider's exception
 * as its cause; every other failure keeps its class. Blocks the calling thread like the query does: never on the main thread.
 */
internal object BoundedQuery {
    /** The query did not answer within [afterMs] and was cancelled. */
    const val ACK_GRACE_MS = 1_000L

    class TimedOut(val afterMs: Long, cause: Throwable) : RuntimeException("provider query timed out after $afterMs ms", cause)

    fun <T> within(
        timeoutMs: Long,
        scope: CoroutineScope = ProcessScope.scope,
        ackGraceMs: Long = ACK_GRACE_MS,
        onNoAck: (Long) -> Unit = ::logNoAck,
        query: (CancellationSignal) -> T,
    ): T {
        val signal = CancellationSignal()
        val timedOut = AtomicBoolean(false)
        val ended = AtomicBoolean(false)
        val said = AtomicBoolean(false)
        fun sayOnce() { if (said.compareAndSet(false, true)) onNoAck(timeoutMs) }
        val timer = scope.launch {
            delay(timeoutMs); timedOut.set(true); signal.cancel()
            // A provider that honours the cancel ends the query with OperationCanceledException within the grace; one that does not is said (documented LOW).
            delay(ackGraceMs); if (!ended.get()) sayOnce()
        }
        try {
            val answer = query(signal)
            // Answered after the bound without ever noticing the cancel.
            if (timedOut.get()) sayOnce()
            return answer
        } catch (e: OperationCanceledException) {
            if (timedOut.get()) throw TimedOut(timeoutMs, e)
            throw e
        } finally {
            ended.set(true)
            timer.cancel()
        }
    }

    internal fun logNoAck(afterMs: Long) =
        AppLogger.w("CV:BoundedQuery", "Provider query passed its $afterMs ms bound without acknowledging the cancel; it may still hold the caller")
}
