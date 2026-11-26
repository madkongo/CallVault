/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The real phone behind [RecorderWdWatch], and the one watch per recorder process, on its OWN thread (never the shared recorder-worker looper, which serialises capture
 * start and stop). Reads are in process (see [InProcessSettings]); each binder call runs on a single reader thread and the watch waits at most [READ_CAP_MS] for it, so a hung
 * provider is a FAILED READ (never a value, never a change) and the next poll finds the reader busy and also fails, until it recovers.
 * The spawn fallback (`settings get global`) runs only after an in-process failure, is logged once per cause, and is capped per day; past the cap no read is made and the watch
 * writes a BREAK record.
 */
internal object RecorderWdWatchHost {
    private const val TAG = "CV:WdWatch"
    private const val KEY = "adb_wifi_enabled"
    private const val OWN_WRITE_MS = 10_000L
    private const val APP_CALLED_MS = 120_000L
    const val READ_CAP_MS = 1_000L
    const val SPAWN_FALLBACKS_PER_DAY = 50

    private val external = File("/sdcard/Android/data/${BuildConfig.APPLICATION_ID}/files")
    private val own = File("/data/local/tmp/callvault")

    @Volatile private var watch: RecorderWdWatch? = null
    @Volatile private var ownWriteValue = -1
    @Volatile private var ownWriteAt = 0L

    /** The recorder wrote [value] to the switch (called by the write path), so the change it causes is flagged ours. */
    fun noteOwnWrite(value: Int) { ownWriteValue = value; ownWriteAt = SystemClock.elapsedRealtime() }

    @Synchronized fun start() {
        if (watch != null) return
        val thread = HandlerThread("cv-wd-watch").apply { start() }
        val w = RecorderWdWatch(Phone(Handler(thread.looper)), WdWatchLog(listOf(own, external))) { AppLogger.i(TAG, it) }
        watch = w
        runCatching { w.start() }.onFailure { AppLogger.w(TAG, "the Wireless debugging watch could not start: ${it.javaClass.simpleName}") }
    }

    /** The answer for the app, from memory; null while no watch runs. */
    fun since(bootId: Int, seq: Long): Array<String>? = watch?.since(bootId, seq)

    private class Phone(private val handler: Handler) : WdWatchPhone {
        private val settings = InProcessSettings()
        private val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "cv-wd-read").apply { isDaemon = true } }
        private var bootKnown: Int? = null
        private val allowance = SpawnAllowance(SPAWN_FALLBACKS_PER_DAY)
        private var fallbackSaid = false

        /** One in-process read, bounded: null on any failure (a thrown call, a timeout, a busy reader). */
        private fun readSetting(key: String): String? = try {
            reader.submit(Callable { settings.getGlobal(key) }).get(READ_CAP_MS, TimeUnit.MILLISECONDS)
        } catch (t: TimeoutException) { null } catch (t: Throwable) { null }

        override fun readValue(): WdRead {
            val inProcess = readSetting(KEY)?.trim()?.toIntOrNull()
            if (inProcess == 0 || inProcess == 1) return WdRead.Value(inProcess)
            // An in-process failure: the spawn only as a logged, capped fallback.
            if (!allowance.tryTake(SystemClock.elapsedRealtime())) return WdRead.Capped
            if (!fallbackSaid) { fallbackSaid = true; AppLogger.w(TAG, "the in-process settings read failed; using the spawn fallback (at most $SPAWN_FALLBACKS_PER_DAY a day)") }
            val spawned = WirelessDebuggingApproval.getGlobalSetting(KEY)?.toIntOrNull()
            return if (spawned == 0 || spawned == 1) WdRead.Value(spawned) else WdRead.Failed
        }

        /** Never cached while invalid: re-read until valid. */
        override fun bootCount(): Int? {
            bootKnown?.let { return it }
            val v = readSetting("boot_count")?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
            if (v != null) bootKnown = v
            return v
        }

        override fun wallMs(): Long = System.currentTimeMillis()
        override fun elapsedMs(): Long = SystemClock.elapsedRealtime()

        override fun lookAround(atEpochMs: Long): Pair<String, String> {
            val fields = WdEvidenceProbe.collect(atEpochMs, BuildConfig.APPLICATION_ID).split(';').drop(1)
                .mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            val focus = fields["focus"]?.let { if (it.startsWith("pkg:")) WdWatchRecord.focusPackage(it.removePrefix("pkg:")) else it } ?: "na"
            return focus to (fields["adbmgr"] ?: "na")
        }

        override fun appRecentlyCalled(): Boolean = (AppStartBinderSender.sinceLastClientCallMs() ?: Long.MAX_VALUE) < APP_CALLED_MS

        override fun shutdownRequested(): Boolean = runCatching { InProcessSettings.systemProperty("sys.shutdown.requested").isNotEmpty() }.getOrDefault(false)

        override fun ownWriteRecent(value: Int): Boolean = ownWriteValue == value && SystemClock.elapsedRealtime() - ownWriteAt in 0..OWN_WRITE_MS

        override fun postDelayed(delayMs: Long, job: () -> Unit) { handler.postDelayed({ runCatching(job).onFailure { AppLogger.w(TAG, "a watch step failed: ${it.javaClass.simpleName}") } }, delayMs) }
    }
}

/** At most [perDay] spawns of the fallback read per 24 hours of uptime: past that no read is made (the watch writes a BREAK record). */
internal class SpawnAllowance(private val perDay: Int, private val dayMs: Long = 24 * 60 * 60 * 1000L) {
    private var day = Long.MIN_VALUE
    private var taken = 0

    @Synchronized fun tryTake(nowMs: Long): Boolean {
        val d = nowMs / dayMs
        if (d != day) { day = d; taken = 0 }
        if (taken >= perDay) return false
        taken++
        return true
    }
}
