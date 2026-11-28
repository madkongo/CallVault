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

/**
 * The recorder's API level, read once per binder (G02-E §2c, E1, r2 L1). A recorder older than 2.5.2 does not know
 * `recorderApiLevel`: its `onTransact` returns false and the proxy reads 0 from the empty reply. A throw is 0 for THIS start only
 * and is never cached, so a healthy new recorder is never left on the old method for its binder's lifetime.
 */
object RecorderApiLevel {
    private val cache = WeakHashMap<IBinder, Int>()

    @LegacyAlwaysOnLine
    fun of(service: IRecorderService, log: (String) -> Unit): Int {
        val binder = service.asBinder()
        synchronized(cache) { cache[binder]?.let { return it } }
        return try {
            val level = service.recorderApiLevel()
            synchronized(cache) { cache[binder] = level }
            level
        } catch (e: android.os.RemoteException) {
            log("journal: the recorder's level could not be read (${e.javaClass.simpleName}); this start uses the old method, the next one asks again")
            0
        } catch (e: RuntimeException) {
            log("journal: the recorder's level could not be read (${e.javaClass.simpleName}); this start uses the old method, the next one asks again")
            0
        }
    }

    /**
     * The onDaemonReady pre-probe (§2c): reads the level once for a fresh binder, bounded (the recorder answers at once; a hung one
     * costs at most [PREFETCH_CAP_MS] on the callback thread), so the call-start path rarely pays for it. A timeout or a throw caches
     * nothing: the start probes again (r2 L1).
     */
    @LegacyAlwaysOnLine
    fun prefetch(service: IRecorderService, log: (String) -> Unit) {
        com.baba.callvault.integrations.adb.BoundedCall.run("cv-recorder-level", PREFETCH_CAP_MS, log) { of(service, log) }
    }

    const val PREFETCH_CAP_MS = 2_000L

    internal fun clearForTest() = synchronized(cache) { cache.clear() }
}

/**
 * Starts a recorder capture with the method chosen BEFORE the start (G02-E §2c): `…2` with the journal when the recorder's level is
 * 1 or more, the old method otherwise. Never a retry: a `false` from `startVoipRecording2` is a real refusal, returned as it is.
 * The app's own copy of [journalFd] is closed on every exit (the recorder holds its received copy).
 */
object RecorderStart {
    @LegacyAlwaysOnLine
    fun recording(
        service: IRecorderService, source: String, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?,
        log: (String) -> Unit,
    ) {
        try {
            if (journalFd != null && RecorderApiLevel.of(service, log) >= 1) {
                service.startRecording2(source, codec, bitRate, outFd, journalFd)
            } else {
                if (journalFd != null) log("journal: off reason=old_recorder")
                service.startRecording(source, codec, bitRate, outFd)
            }
        } finally {
            runCatching { journalFd?.close() }
        }
    }

    @LegacyAlwaysOnLine
    fun voip(
        service: IRecorderService, codec: String, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?, log: (String) -> Unit,
    ): Boolean {
        try {
            return if (journalFd != null && RecorderApiLevel.of(service, log) >= 1) {
                service.startVoipRecording2(codec, bitRate, outFd, journalFd)
            } else {
                if (journalFd != null) log("journal: off reason=old_recorder")
                service.startVoipRecording(codec, bitRate, outFd)
            }
        } finally {
            runCatching { journalFd?.close() }
        }
    }
}
