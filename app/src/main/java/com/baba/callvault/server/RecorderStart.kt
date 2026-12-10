/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.util.WeakHashMap
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * The recorder's API level, read once per binder (G02-E §2c, E1, r2 L1). A recorder older than 2.5.2 does not know
 * `recorderApiLevel`: its `onTransact` returns false and the proxy reads 0 from the empty reply. A throw is 0 for THIS start only
 * and is never cached, so a healthy new recorder is never left on the old method for its binder's lifetime.
 */
object RecorderApiLevel {
    private val cache = WeakHashMap<IBinder, Int>()

    fun of(service: IRecorderService, log: (SafeLine) -> Unit): Int {
        val binder = service.asBinder()
        synchronized(cache) { cache[binder]?.let { return it } }
        return try {
            val level = service.recorderApiLevel()
            synchronized(cache) { cache[binder] = level }
            level
        } catch (e: android.os.RemoteException) {
            log(SafeLine.of(RecorderLines.RS_LEVEL_UNREADABLE, Arg.cls(e)))
            0
        } catch (e: RuntimeException) {
            log(SafeLine.of(RecorderLines.RS_LEVEL_UNREADABLE, Arg.cls(e)))
            0
        }
    }


    /**
     * The onDaemonReady pre-probe (§2c): reads the level once for a fresh binder, bounded (the recorder answers at once; a hung one
     * costs at most [PREFETCH_CAP_MS] on the callback thread), so the call-start path rarely pays for it. A timeout or a throw caches
     * nothing: the start probes again (r2 L1).
     */
    fun prefetch(service: IRecorderService, log: (SafeLine) -> Unit) {
        com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.RECORDER_LEVEL, PREFETCH_CAP_MS, log) { of(service, log) }
    }


    const val PREFETCH_CAP_MS = 2_000L

    internal fun clearForTest() = synchronized(cache) { cache.clear() }
}

/**
 * Starts a recorder capture with the method chosen BEFORE the start (G02-E §2c): `…2` with the journal when the recorder's level is
 * 1 or more, the old method otherwise. A `false` from `startVoipRecording2` is a real refusal, returned as it is, never retried.
 * BabApps #561: a start with the journal whose transaction failed in the binder goes down [JournalLadder] (the journal without
 * O_APPEND, then no journal) only while the recorder answers and says it is not capturing; the rung that reached it is remembered.
 * The app's own copy of [journalFd] is closed on every exit (the recorder holds its received copy).
 */
object RecorderStart {
    fun recording(
        service: IRecorderService, source: String, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?,
        dropAppend: (ParcelFileDescriptor) -> Boolean = JournalAppend::drop, log: (SafeLine) -> Unit,
    ) {
        try {
            // W3-G13 §3.6: no successor swap runs while this start reads the held recorder and makes the call; §17.4: one retry on an identity timeout.
            SwapStartGate.start(service, held = { RecorderConnection.service }) { svc ->
                if (journalFd != null && RecorderApiLevel.of(svc, log) >= 1) {
                    JournalLadder.start(
                        svc, journalFd, dropAppend, log,
                        withJournal = { j -> RecorderIdentityRetry.call { svc.startRecording2(source, codec, bitRate, outFd, j) } },
                        without = { RecorderIdentityRetry.call { svc.startRecording(source, codec, bitRate, outFd) } },
                        started = { true },
                    )
                } else {
                    RecorderIdentityRetry.call {
                        if (journalFd != null) log(SafeLine.of(RecorderLines.RS_JOURNAL_OFF_OLD))
                        svc.startRecording(source, codec, bitRate, outFd)
                    }
                }
            }
        } finally {
            runCatching { journalFd?.close() }
        }
    }


    fun voip(
        service: IRecorderService, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?,
        dropAppend: (ParcelFileDescriptor) -> Boolean = JournalAppend::drop, log: (SafeLine) -> Unit,
    ): Boolean {
        try {
            return SwapStartGate.start(service, held = { RecorderConnection.service }) { svc ->
                if (journalFd != null && RecorderApiLevel.of(svc, log) >= 1) {
                    JournalLadder.start(
                        svc, journalFd, dropAppend, log,
                        withJournal = { j -> RecorderIdentityRetry.call { svc.startVoipRecording2(codec, bitRate, outFd, j) } },
                        without = { RecorderIdentityRetry.call { svc.startVoipRecording(codec, bitRate, outFd) } },
                        started = { it },
                    )
                } else {
                    RecorderIdentityRetry.call {
                        if (journalFd != null) log(SafeLine.of(RecorderLines.RS_JOURNAL_OFF_OLD))
                        svc.startVoipRecording(codec, bitRate, outFd)
                    }
                }
            }
        } finally {
            runCatching { journalFd?.close() }
        }
    }

}

/**
 * W3-G13 §17.4: the recorder answers "identity check timed out" when its package read did not return in time (the read keeps running and caches its
 * proof). The app asks once more; a second timeout fails that start and is told as IDENTITY_CHECK_TIMEOUT by the caller's existing failure path.
 */
internal object RecorderIdentityRetry {
    fun isTimeout(t: Throwable): Boolean = t is SecurityException && t.message == RecorderClientPolicy.TIMED_OUT_MESSAGE

    fun isRefused(t: Throwable): Boolean = t is SecurityException && t.message == RecorderClientPolicy.REFUSED_MESSAGE

    /** A start that failed for a trust reason is told on Home (§17.3); one that worked clears it ([tell] false: a probe, not a start). The failure still propagates. */
    fun <T> call(pauseMs: Long = RETRY_PAUSE_MS, sleep: (Long) -> Unit = { Thread.sleep(it) }, tell: Boolean = true, block: () -> T): T {
        try {
            return told(tell, block)
        } catch (e: SecurityException) {
            if (!isTimeout(e)) throw e
        }
        sleep(pauseMs)
        return told(tell, block)
    }

    private fun <T> told(tell: Boolean, block: () -> T): T {
        if (!tell) return block()
        val out = try {
            block()
        } catch (e: SecurityException) {
            when {
                isRefused(e) -> TrustNotices.onNotRecorded(TrustNotices.NotRecorded.RECORDER_REFUSED_CALLER)
                isTimeout(e) -> TrustNotices.onNotRecorded(TrustNotices.NotRecorded.IDENTITY_CHECK_TIMEOUT)
            }
            throw e
        }
        TrustNotices.onStartWorked()
        return out
    }

    private const val RETRY_PAUSE_MS = 250L
}
