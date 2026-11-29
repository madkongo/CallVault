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
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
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

    fun ofTyped(service: IRecorderService, log: (SafeLine) -> Unit): Int {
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

    /** [of] with the log as text, for the callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun of(service: IRecorderService, log: (String) -> Unit): Int = ofTyped(service) { line: SafeLine -> log(line.render()) }

    /**
     * The onDaemonReady pre-probe (§2c): reads the level once for a fresh binder, bounded (the recorder answers at once; a hung one
     * costs at most [PREFETCH_CAP_MS] on the callback thread), so the call-start path rarely pays for it. A timeout or a throw caches
     * nothing: the start probes again (r2 L1).
     */
    fun prefetchTyped(service: IRecorderService, log: (SafeLine) -> Unit) {
        com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.RECORDER_LEVEL, PREFETCH_CAP_MS, log) { ofTyped(service, log) }
    }

    /** [prefetch] with the log as text, for the callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun prefetch(service: IRecorderService, log: (String) -> Unit) = prefetchTyped(service) { line: SafeLine -> log(line.render()) }

    const val PREFETCH_CAP_MS = 2_000L

    internal fun clearForTest() = synchronized(cache) { cache.clear() }
}

/**
 * Starts a recorder capture with the method chosen BEFORE the start (G02-E §2c): `…2` with the journal when the recorder's level is
 * 1 or more, the old method otherwise. Never a retry: a `false` from `startVoipRecording2` is a real refusal, returned as it is.
 * The app's own copy of [journalFd] is closed on every exit (the recorder holds its received copy).
 */
object RecorderStart {
    fun recordingTyped(
        service: IRecorderService, source: String, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?,
        log: (SafeLine) -> Unit,
    ) {
        try {
            if (journalFd != null && RecorderApiLevel.ofTyped(service, log) >= 1) {
                service.startRecording2(source, codec, bitRate, outFd, journalFd)
            } else {
                if (journalFd != null) log(SafeLine.of(RecorderLines.RS_JOURNAL_OFF_OLD))
                service.startRecording(source, codec, bitRate, outFd)
            }
        } finally {
            runCatching { journalFd?.close() }
        }
    }

    /** [recording] with the log as text, for the callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun recording(
        service: IRecorderService, source: String, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?,
        log: (String) -> Unit,
    ) = recordingTyped(service, source, codec, bitRate, outFd, journalFd) { line: SafeLine -> log(line.render()) }

    fun voipTyped(
        service: IRecorderService, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?, log: (SafeLine) -> Unit,
    ): Boolean {
        try {
            return if (journalFd != null && RecorderApiLevel.ofTyped(service, log) >= 1) {
                service.startVoipRecording2(codec, bitRate, outFd, journalFd)
            } else {
                if (journalFd != null) log(SafeLine.of(RecorderLines.RS_JOURNAL_OFF_OLD))
                service.startVoipRecording(codec, bitRate, outFd)
            }
        } finally {
            runCatching { journalFd?.close() }
        }
    }

    /** [voip] with the log as text, for the callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun voip(
        service: IRecorderService, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?, log: (String) -> Unit,
    ): Boolean = voipTyped(service, codec, bitRate, outFd, journalFd) { line: SafeLine -> log(line.render()) }
}
