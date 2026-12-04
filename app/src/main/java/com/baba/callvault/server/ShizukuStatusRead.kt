/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.os.Looper
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import java.util.concurrent.atomic.AtomicBoolean

/** What a screen knows about Shizuku (BabApps #505): not yet read, read, or the server did not answer in time. */
sealed class ShizukuStatusReading {
    /** The read has not come back yet; the screen says "checking". */
    object Checking : ShizukuStatusReading()

    /** A hung, silent or unreadable server. UNKNOWN, never "not running": the screen says it does not answer. */
    object NotAnswering : ShizukuStatusReading()

    data class Known(val status: ShizukuStatus) : ShizukuStatusReading()
}

/**
 * The bounded way to read Shizuku's status (the pings inside ShizukuBackend, such as its stop and start, have their own bounded slots). `Shizuku.pingBinder()` and `checkSelfPermission()` are binder transactions: on a hung
 * server (kill -STOP) they block for as long as it is hung, and a caller on the main thread froze the app (BabApps #505, #506).
 * So the read runs on a bounded worker, a hung server is [ShizukuStatusReading.NotAnswering], and an answer is kept for [CACHE_MS].
 * A caller on the main thread never waits at all: it gets the last reading (up to [MAIN_STALE_MS] old) and a background refresh is started.
 */
internal object ShizukuStatusRead {

    const val CAP_MS = 1_500L

    /** A reading this young answers a [status] call without asking the server again. */
    const val CACHE_MS = 1_000L

    /** The oldest reading a main-thread caller may be given. */
    const val MAIN_STALE_MS = 30_000L

    /** Test seam: the read itself. Defaults to the raw, blocking read, which only this object may call (always on a bounded worker). */
    @Volatile internal var reader: (Context) -> ShizukuStatus = { blocking(it) }

    /** The raw read: two binder calls that block as long as the server is hung. Only [read] calls it, on a bounded worker. */
    private fun blocking(context: Context): ShizukuStatus = ShizukuStatus.of(
        isRunning = ShizukuBackend.isRunning(), hasPermission = ShizukuBackend.hasPermission(), isInstalled = ShizukuBackend.isInstalled(context),
    )

    /** Test seam: whether the calling thread is the main thread. */
    @Volatile internal var onMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() }

    /** Test seam: where a main-thread caller's refresh runs. */
    @Volatile internal var offMain: (Runnable) -> Unit = { ShizukuBackend.offMain(it) }

    private class Taken(val reading: ShizukuStatusReading, val atMs: Long)

    @Volatile private var taken: Taken? = null

    /** Bumped when Shizuku dies: a read that began before it must not refill the cache afterwards. */
    private val deaths = java.util.concurrent.atomic.AtomicInteger()
    private val refreshing = AtomicBoolean(false)

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    internal fun forgetForTest() {
        taken = null
        deaths.set(0)
        refreshing.set(false)
        reader = { blocking(it) }
        onMainThread = { Looper.myLooper() == Looper.getMainLooper() }
        offMain = { ShizukuBackend.offMain(it) }
    }

    /** A real read on a bounded worker (never cached on the way in); the result is remembered. Callers run off the main thread. */
    fun read(context: Context): ShizukuStatusReading {
        val deathsAtStart = deaths.get()
        val beganMs = nowMs() // dated when the read BEGAN (G07-B r2 L4): a slow answer is not fresher than it was
        val reading = when (val r = BoundedCall.run(BoundedName.SHIZUKU_STATUS, CAP_MS, log = { SetupLog.w(SetupTag.SHIZUKU_BACKEND, it) }, queueMs = CAP_MS) { reader(context) }) {
            is BoundedResult.Done -> ShizukuStatusReading.Known(r.value)
            else -> ShizukuStatusReading.NotAnswering
        }
        val previous = taken
        if (deathsAtStart == deaths.get() && (previous == null || beganMs >= previous.atMs)) taken = Taken(reading, beganMs)
        return reading
    }

    /**
     * The status for code that needs a [ShizukuStatus] (the setup checks, the keep-alive, the mode switch). Never blocks the main thread
     * and never longer than the cap plus the queue wait elsewhere. A server that does not answer reads as [ShizukuStatus.NOT_ANSWERING]:
     * UNKNOWN, never "not running" (the read itself already logged the silence). A caller treats it as not READY and never
     * starts, stops or kills on it.
     */
    fun status(context: Context): ShizukuStatus {
        val now = nowMs()
        val last = taken
        if (onMainThread()) {
            refreshInBackground(context)
            return last?.takeIf { now - it.atMs in 0..MAIN_STALE_MS }?.reading.toStatus()
        }
        if (last != null && now - last.atMs in 0..CACHE_MS) return last.reading.toStatus()
        return read(context).toStatus()
    }

    /**
     * For the call path's bring-up (a worker, under the Shizuku lock): never answers from a main-thread guess, and never waits longer than
     * the cap plus the queue wait, even if a caller is wrongly on main. A cold "not answering" there would refuse a start that could work.
     */
    fun statusBounded(context: Context): ShizukuStatus {
        val now = nowMs()
        val last = taken
        // Only a positive READY may be served from the cache: a cached "not answering" (a slow moment) must never refuse a call's bring-up.
        if (last != null && now - last.atMs in 0..CACHE_MS && (last.reading as? ShizukuStatusReading.Known)?.status == ShizukuStatus.READY) return ShizukuStatus.READY
        return read(context).toStatus()
    }

    /** A read that never comes from the cache, for code that dates it (the status cache writers): a cached READY must not outlive a death mark. */
    fun statusFresh(context: Context): ShizukuStatus = read(context).toStatus()

    /** Forgets the remembered reading (Shizuku just died: whatever was read before is no longer evidence about now). */
    fun invalidate() { deaths.incrementAndGet(); taken = null }

    private fun refreshInBackground(context: Context) {
        val last = taken
        if (last != null && nowMs() - last.atMs in 0..CACHE_MS) return
        if (!refreshing.compareAndSet(false, true)) return
        runCatching { offMain(Runnable { try { read(context) } finally { refreshing.set(false) } }) }
            .onFailure { refreshing.set(false) }
    }

    private fun ShizukuStatusReading?.toStatus(): ShizukuStatus = (this as? ShizukuStatusReading.Known)?.status ?: ShizukuStatus.NOT_ANSWERING

    /**
     * Who the running server runs as, from ONE bounded probe ([ShizukuBackend.probe], which has its own cap): null when no server answers,
     * UNKNOWN when it hangs or its uid is unreadable. For the off-Wi-Fi warning, which says a different thing for each. Off the main thread.
     */
    fun serverKind(): com.baba.callvault.integrations.adb.ShizukuServerKind? =
        com.baba.callvault.integrations.adb.ShizukuServerKind.ofProbe(ShizukuBackend.probe())

    /** Whether a server answers: true only on a positive answer within the cap. */
    fun isRunning(context: Context): Boolean = (read(context) as? ShizukuStatusReading.Known)?.status?.let { it != ShizukuStatus.NOT_RUNNING && it != ShizukuStatus.NOT_INSTALLED } == true
}
