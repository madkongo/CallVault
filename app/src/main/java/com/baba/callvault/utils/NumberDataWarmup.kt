/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.PhoneNumberManager.Companion.normalisePhoneNumber
import com.google.i18n.phonenumbers.PhoneNumberUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor

/**
 * Loads libphonenumber and the regions CallVault will compare numbers in, once per process, on IO (G03-B r2, Kotlin M1).
 *
 * The app-call start check runs on the main thread and may not build the library or read its data there
 * ([NumberDataGuard]). This warms it ahead of time: the [PhoneNumberManager] instance, the home region, every number on
 * the user's ignore and record-only lists (their regions), and any region a no-load check found cold. It also reads the
 * SIM and network country here (a binder read for the network), so the main thread only reads [cachedRegion].
 *
 * **Cost.** Once per process start, triggered at app start and when app-call detection registers; later requests are a
 * flag check. Never periodic. A cold region found later costs one small extra load. The always-on line `number data
 * warm: …` gives the CPU and wall time and the heap growth measured on the phone. 📐 On the Mac JVM: see the G03-B r2
 * report (NumberDataWarmupTest prints it).
 *
 * **Failure.** A warm-up that throws (an unreadable asset) leaves the data cold: the app-call check stays UNSURE, which
 * records. It is retried after [BACKOFF_MS], at most [MAX_TRIES] times in all, then one always-on line, and no more.
 */
object NumberDataWarmup {

    private const val TAG = "CV:NumberWarm"
    const val COUNTRY_TTL_MS = 24L * 60 * 60 * 1000
    /** r3 B2-1: a guessed country (locale, none, or read before the SIM was ready) is re-read after 5 minutes. */
    const val GUESS_TTL_MS = 5L * 60 * 1000

    /** Whether a request has IO work to do; otherwise it is the no-op flag check. Pure. */
    fun needsWork(done: Boolean, hasCold: Boolean, countryStale: Boolean): Boolean = !done || hasCold || countryStale
    const val MAX_TRIES = 3
    private val BACKOFF_MS = longArrayOf(2_000L, 10_000L)

    /** Run-once bookkeeping with a bounded retry; the callbacks are re-checks waiting for the warm-up. Pure. */
    class Once(private val backoffMs: LongArray, private val maxTries: Int = MAX_TRIES) {
        private var tries = 0
        private var running = false
        private var done = false
        private var gaveUp = false
        private val waiting = mutableListOf<() -> Unit>()

        val isDone: Boolean @Synchronized get() = done
        val triesUsed: Int @Synchronized get() = tries

        /** True when the caller should run the warm-up now; false when it is done, running or given up. */
        @Synchronized fun tryStart(): Boolean {
            if (done || running || gaveUp) return false
            running = true
            tries++
            return true
        }

        /** @return the re-checks that waited for it, to run now. */
        @Synchronized fun succeeded(): List<() -> Unit> {
            running = false
            done = true
            return waiting.toList().also { waiting.clear() }
        }

        /** @return the delay before the next try, or null when the tries are used up. */
        @Synchronized fun failed(): Long? {
            running = false
            if (tries >= maxTries) {
                gaveUp = true
                return null
            }
            return backoffMs[(tries - 1).coerceIn(0, backoffMs.lastIndex)]
        }

        /** True: already warm, the caller runs [callback] now. False: queued (or dropped, after a give-up). */
        @Synchronized fun whenDone(callback: () -> Unit): Boolean {
            if (done) return true
            if (!gaveUp) waiting += callback
            return false
        }

        /** After a give-up: drops the waiting re-checks (their calls stay recorded) and says how many. */
        @Synchronized fun droppedOnGiveUp(): Int {
            if (!gaveUp) return 0
            return waiting.size.also { waiting.clear() }
        }
    }

    /**
     * The home country read off the main thread, with its source and age (r3 M2, B2-1). A reading (SIM, network) is fresh
     * for 24 h, a guess for 5 minutes. Past that, [read] still answers the last known country, but as [HomeRegion.Source.STALE]
     * (a guess: SAME or UNSURE, never DIFFERENT) and [isStale] asks the caller for an IO refresh. Never read: NONE. Pure.
     */
    class CountryCache(private val readingTtlMs: Long = COUNTRY_TTL_MS, private val guessTtlMs: Long = GUESS_TTL_MS) {
        @Volatile private var entry: Pair<HomeRegion, Long>? = null

        fun put(region: HomeRegion, atMs: Long) { entry = region to atMs }

        private fun ttl(region: HomeRegion) = if (region.isReading) readingTtlMs else guessTtlMs

        fun isStale(nowMs: Long): Boolean = entry?.let { nowMs - it.second > ttl(it.first) } ?: true

        fun read(nowMs: Long): HomeRegion {
            val (region, at) = entry ?: return NONE
            if (nowMs - at <= ttl(region)) return region
            if (region.iso.isNullOrBlank() || region.source == HomeRegion.Source.NONE) return NONE
            return HomeRegion(region.iso, HomeRegion.Source.STALE)
        }
    }

    /**
     * Loads, into [util], the home region and the region of every number in [listed], plus each file a no-load check
     * asked for ([coldFiles]). A number that does not parse is skipped. @return how many numbers and regions were touched.
     */
    fun warmWith(util: PhoneNumberUtil, home: HomeRegion, listed: Collection<String>, coldFiles: Set<String>): Int {
        var touched = 0
        val homeIso = home.iso?.takeIf { it.isNotBlank() && home.source != HomeRegion.Source.NONE }?.uppercase()
        if (homeIso != null) {
            val example = util.getExampleNumber(homeIso)
            if (example != null) {
                // r3 L3: also parse it in national form, so the home region's national-number parsing is compiled here,
                // not by the first national parse on the main thread.
                runCatching { util.parse(util.format(example, PhoneNumberUtil.PhoneNumberFormat.NATIONAL), homeIso) }
                touched++
            }
        }
        for (raw in listed) {
            val n = normalisePhoneNumber(raw)
            val parsed = runCatching {
                when {
                    n.startsWith("+") -> util.parse(n, "ZZ")
                    homeIso != null -> util.parse(n, homeIso)
                    else -> null
                }
            }.getOrNull() ?: continue
            util.getNationalSignificantNumber(parsed)
            touched++
        }
        for (file in coldFiles) {
            val key = file.substringAfterLast('_')
            val ok = runCatching {
                if (key.isNotEmpty() && key.all { it.isDigit() }) util.getExampleNumberForNonGeoEntity(key.toInt()) else util.getExampleNumber(key)
            }.isSuccess
            if (ok) touched++
        }
        return touched
    }

    private val NONE = HomeRegion(null, HomeRegion.Source.NONE)
    private val once = Once(BACKOFF_MS)
    private val country = CountryCache()
    /** Tests capture the IO work instead of running it. */
    @androidx.annotation.VisibleForTesting internal var ioForTest: Executor? = null

    @androidx.annotation.VisibleForTesting internal fun putCountryForTest(region: HomeRegion, atMs: Long) = country.put(region, atMs)

    private fun executor(): Executor = ioForTest ?: io
    private val io: Executor by lazy { Dispatchers.IO.asExecutor() }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** The home region for a no-load check: read on IO; past its age the last known one as a STALE guess; NONE if never read. */
    fun cachedRegion(): HomeRegion = country.read(SystemClock.elapsedRealtime())

    /**
     * Asks for the warm-up. A flag check when it is done, no region is waiting and the country is fresh; otherwise the
     * work goes to IO. Safe to call from any thread, including main.
     */
    fun request(context: Context) {
        val app = context.applicationContext
        if (!needsWork(once.isDone, NumberDataGuard.hasCold(), country.isStale(SystemClock.elapsedRealtime()))) return
        // Row 39 (#528): one refresh waits in the queue at a time. It clears the flag as it starts, so a request that arrives while it
        // runs (a region found cold meanwhile) queues the next one.
        if (!refreshQueued.compareAndSet(false, true)) return
        try {
            executor().execute {
                refreshQueued.set(false)
                runOnIo(app)
            }
        } catch (t: Throwable) {
            refreshQueued.set(false)
            throw t
        }
    }

    private val refreshQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    @androidx.annotation.VisibleForTesting internal fun resetQueuedForTest() = refreshQueued.set(false)

    /** Runs [recheck] on IO once the warm-up has finished (at once if it has); dropped if the warm-up gave up. */
    fun afterWarm(context: Context, recheck: () -> Unit) {
        val app = context.applicationContext
        if (once.whenDone { runRecheck(app, recheck) }) executor().execute { runRecheck(app, recheck) }
        request(app)
    }

    /** r3 L2: a re-check that throws is its own failure, never the warm-up's. */
    private fun runRecheck(app: Context, recheck: () -> Unit) {
        runCatching(recheck).onFailure {
            CallEndLog.record(app, SafeLine.of(UiLines.NUMBERDATA_RECHECK_FAILED, Arg.cls(it)))
        }
    }

    private fun runOnIo(app: Context) {
        if (once.tryStart()) {
            fullWarm(app)
            return
        }
        if (!once.isDone) return
        // After the once-per-process warm-up: a region a no-load check found cold, or a country older than 24 h.
        runCatching {
            val manager = PhoneNumberManager.getInstance(app)
            if (country.isStale(SystemClock.elapsedRealtime())) country.put(manager.homeRegion(), SystemClock.elapsedRealtime())
            val cold = NumberDataGuard.drainCold()
            if (cold.isNotEmpty()) warmWith(manager.phoneUtil, country.read(SystemClock.elapsedRealtime()), emptyList(), cold)
        }.onFailure { AppLogger.w(TAG, "Late warm of number data failed: ${it.javaClass.simpleName}") }
    }

    private fun fullWarm(app: Context) {
        val rt = Runtime.getRuntime()
        val heap0 = rt.totalMemory() - rt.freeMemory()
        val cpu0 = SystemClock.currentThreadTimeMillis()
        val wall0 = SystemClock.elapsedRealtime()
        val waiting = try {
            val manager = PhoneNumberManager.getInstance(app)
            val home = manager.homeRegion()
            country.put(home, SystemClock.elapsedRealtime())
            val listed = listedNumbers(app)
            val touched = warmWith(manager.phoneUtil, home, listed, NumberDataGuard.drainCold())
            val heapKb = (rt.totalMemory() - rt.freeMemory() - heap0) / 1024
            CallEndLog.record(
                app,
                SafeLine.of(
                    UiLines.NUMBERDATA_WARM,
                    Arg.count(touched), Arg.count(listed.size),
                    Arg.ms(SystemClock.currentThreadTimeMillis() - cpu0), Arg.ms(SystemClock.elapsedRealtime() - wall0),
                    Arg.count(heapKb.toInt()), Arg.count(once.triesUsed), Arg.region(home.label),
                ),
            )
            once.succeeded()
        } catch (t: Throwable) {
            // r3 L1: Throwable, not Exception: a LinkageError (the library's static set-up) or an OutOfMemoryError must
            // also end the try, count against the cap and, at the cap, drop the waiting re-checks (they hold a Context).
            onWarmFailed(app, t)
            return
        }
        // r3 L2: outside the try, each on its own: a failing re-check is not a failed warm-up.
        waiting.forEach { it() }
    }

    private fun onWarmFailed(app: Context, t: Throwable) {
        val failureClass = t.javaClass.simpleName
        val delay = once.failed()
        if (delay == null) {
            val dropped = once.droppedOnGiveUp()
            CallEndLog.record(app, SafeLine.of(UiLines.NUMBERDATA_GAVE_UP, Arg.count(MAX_TRIES), Arg.cls(t), Arg.count(dropped)))
        } else {
            AppLogger.w(TAG, "Number data warm failed ($failureClass); retrying in ${delay / 1000} s")
            mainHandler.postDelayed({ request(app) }, delay)
        }
    }

    private fun listedNumbers(app: Context): List<String> {
        val p = AppPreferences(app)
        return (p.getIgnoredContactsIncoming() + p.getIgnoredContactsOutgoing() +
            p.getRecordOnlyContactsIncoming() + p.getRecordOnlyContactsOutgoing()).toList()
    }
}
