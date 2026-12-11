/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The low-space watch during a call (G16 §5.2, M7, M8), owned by RecordingForegroundService: created in its `onCreate`, started at
 * capture start with the session id, stopped in the stop path and in `onDestroy`, shut down in `onDestroy` and never recreated.
 *
 * Ticks run on the service's scope (Dispatchers.IO), not a thread of their own. Every [INTERVAL_MS] a tick reads the free space, keeps the session's minimum (M8: the wording at the end reads the minimum, not the
 * reading at stop), and below [LOW_BYTES] asks Android to free cached data ([freeCache], at most once per [ALLOCATE_EVERY_MS]) and
 * gives the existing once-per-episode warning ([warn]). A tick for a session that is no longer current returns at once.
 * Cost: 120 statfs per hour of call; a binder call only when low; no process spawn.
 */
class InCallSpaceWatch(
    private val ticker: Ticker,
    private val freeBytes: () -> Long,
    private val freeCache: () -> Unit,
    private val warn: () -> Unit,
    private val log: (SafeLine) -> Unit,
    private val elapsed: () -> Long,
) {

    /** The thread the ticks run on. The real one is a single-thread scheduled executor; tests drive it by hand. */
    interface Ticker {
        /** Runs [task] now and then every [intervalMs]; the returned handle cancels it. */
        fun every(intervalMs: Long, task: () -> Unit): () -> Unit
        /** Runs [task] once, on the ticker's thread; false when it can no longer run anything (its owner is gone). */
        fun once(task: () -> Unit): Boolean
        fun shutdown()
    }

    /** The current session and what its ticks saw; replaced as one object, so a tick never mixes two sessions. */
    private class Session(val id: Long) {
        @Volatile var minFree: Long = -1L
        @Volatile var ticks = 0
        @Volatile var unreadable = 0
        @Volatile var freed = 0
        @Volatile var lastFreeAt = Long.MIN_VALUE
    }

    @Volatile private var session: Session? = null
    @Volatile private var cancel: (() -> Unit)? = null
    @Volatile private var shut = false

    /** Capture started for [sessionId]: a fresh minimum, ticks every [INTERVAL_MS]. Never throws; a no-op after [shutdown]. */
    @Synchronized
    fun start(sessionId: Long) {
        if (shut) return
        cancel?.invoke()
        val s = Session(sessionId)
        session = s
        cancel = runCatching { ticker.every(INTERVAL_MS) { tick(s) } }.getOrNull()
    }

    /**
     * The stop path: no tick runs for this session from now on (one already running sees it is no longer current). Returns the
     * session's minimum free bytes (null when none was read) for the stop-time wording, and writes the session line off this thread.
     */
    @Synchronized
    fun stop(): Long? {
        val s = session ?: return null
        session = null
        cancel?.invoke()
        cancel = null
        val min = s.minFree.takeIf { it >= 0L }
        val line: SafeLine = SafeLine.of(
            CallLines.FS_IN_CALL,
            Arg.seq(s.id.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()),
            CallWords.megabytes(min ?: -1L),
            Arg.count(s.ticks),
            Arg.count(s.unreadable),
            Arg.count(s.freed),
        )
        // Off this thread when the ticker can still run it; written here when it cannot (onDestroy cancels the service scope before
        // the stop path runs), so the line is never dropped (round 2, L1).
        val queued = runCatching { ticker.once { runCatching { log(line) } } }.getOrDefault(false)
        if (!queued) runCatching { log(line) }
        return min
    }

    /** onDestroy: after the stop path. The thread goes and is never made again; a later [start] does nothing. */
    @Synchronized
    fun shutdown() {
        stop()
        shut = true
        runCatching { ticker.shutdown() }
    }

    /** The lowest free space this session's ticks read; null when no tick has read it, or the session is not current. */
    fun minFreeBytes(sessionId: Long): Long? = session?.takeIf { it.id == sessionId }?.minFree?.takeIf { it >= 0L }

    private fun tick(s: Session) {
        if (session !== s) return // a tick for a session that is no longer current
        runCatching {
            s.ticks++
            val free = freeBytes()
            if (free < 0L) { s.unreadable++; return@runCatching }
            if (s.minFree < 0L || free < s.minFree) s.minFree = free
            if (free >= LOW_BYTES) return@runCatching
            val now = elapsed()
            if (s.lastFreeAt == Long.MIN_VALUE || now - s.lastFreeAt >= ALLOCATE_EVERY_MS) {
                s.lastFreeAt = now
                s.freed++
                freeCache()
            }
            warn()
        }
    }

    companion object {
        const val INTERVAL_MS = 30_000L
        const val ALLOCATE_EVERY_MS = 5 * 60_000L
        const val LOW_BYTES = 2 * FreeSpacePolicy.CUT_SHORT_BYTES

        /** The service's watch, on its [scope] (IO); free space and the cache request as at call start. */
        fun forService(context: android.content.Context, scope: kotlinx.coroutines.CoroutineScope): InCallSpaceWatch {
            val app = context.applicationContext
            fun record(line: SafeLine) = com.baba.callvault.system.diagnostics.CallEndLog.record(app, line)
            return InCallSpaceWatch(
                ScopeTicker(scope),
                freeBytes = { FreeSpaceMonitor.freeBytes(app) },
                freeCache = { FreeSpaceMonitor.freeCachedData(app) },
                warn = { FreeSpaceMonitor.check(app, logLine = false) },
                log = ::record,
                elapsed = android.os.SystemClock::elapsedRealtime,
            )
        }
    }

    /**
     * The real [Ticker] (round 2, M3): coroutines on the service's own scope, on Dispatchers.IO (a tick may make the blocking
     * allocateBytes binder call). No thread of its own: the service cancels the scope in onDestroy, which ends every tick.
     */
    private class ScopeTicker(private val scope: kotlinx.coroutines.CoroutineScope) : Ticker {
        override fun every(intervalMs: Long, task: () -> Unit): () -> Unit {
            val job = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                while (isActive) {
                    task()
                    kotlinx.coroutines.delay(intervalMs)
                }
            }
            return { job.cancel() }
        }

        override fun once(task: () -> Unit): Boolean {
            if (!scope.isActive) return false
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { task() }
            return true
        }

        /** The scope is the service's; it is cancelled there, in onDestroy. */
        override fun shutdown() = Unit
    }
}


/**
 * Asks Android to free cached files so [need] bytes are available (G16 §5.2): the real calls behind one seam for tests.
 *
 * What this can clear of CallVault's own (round 2, L6); none holds a recording (staging, waiting and published files are in filesDir,
 * the debug log and the copier's list in noBackupFilesDir):
 * - merge-temp downloads: a failed merge with its message (MergeTempVanishTest);
 * - cloud pass files and pieces: the pass fails and is retried (CloudPassVanishTest);
 * - transcribe-passes checkpoints (PassCheckpoint): a cloud run re-sends its passes (a quota cost, no data loss);
 * - updates/ APK: downloaded again; transcript share files and logs/ share copies: written again on the next tap;
 * - ClipCutter clips: cut again; the scrcpy server jar only in the fallback when getExternalFilesDir is null: pushed again.
 */
internal object CacheFreeing {

    interface Volume {
        /** What can be made available (free plus clearable cache), or throws. */
        fun allocatable(): Long
        /** Asks installd to clear caches until [bytes] are available; throws IOException when it cannot. */
        fun allocate(bytes: Long)
        fun free(): Long
    }

    /**
     * Frees cached data for [need] bytes, capped by what is allocatable, and returns the always-on line saying what happened. The
     * IOException keeps the existing warning (the caller's); nothing here refuses or stops a recording.
     */
    fun run(volume: Volume, need: Long): SafeLine {
        val before = runCatching { volume.free() }.getOrDefault(-1L)
        val allocatable = runCatching { volume.allocatable() }.getOrElse {
            return SafeLine.of(CallLines.FS_ALLOCATABLE_UNREADABLE, Arg.cls(it), CallWords.megabytes(before))
        }
        val target = minOf(need, allocatable)
        if (target <= before) return SafeLine.of(CallLines.FS_NO_CACHE, CallWords.megabytes(before), CallWords.megabytes(allocatable))
        return try {
            volume.allocate(target)
            SafeLine.of(CallLines.FS_ASKED, CallWords.megabytes(before), CallWords.megabytes(runCatching { volume.free() }.getOrDefault(-1L)))
        } catch (e: java.io.IOException) {
            SafeLine.of(CallLines.FS_COULD_NOT_IO, CallWords.megabytes(before))
        } catch (e: RuntimeException) {
            SafeLine.of(CallLines.FS_COULD_NOT_RT, Arg.cls(e), CallWords.megabytes(before))
        }
    }

    /** The phone's own volume (where staging and the app's files are), through [android.os.storage.StorageManager]. */
    class Phone(context: android.content.Context) : Volume {
        private val app = context.applicationContext
        private val storage = app.getSystemService(android.os.storage.StorageManager::class.java)
        private val uuid by lazy { storage.getUuidForPath(app.filesDir) }
        override fun allocatable(): Long = storage.getAllocatableBytes(uuid)
        override fun allocate(bytes: Long) = storage.allocateBytes(uuid, bytes)
        override fun free(): Long = app.filesDir.usableSpace
    }
}
