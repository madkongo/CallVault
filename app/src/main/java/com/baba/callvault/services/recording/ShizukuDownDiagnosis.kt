/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.ShizukuStatusCache
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/**
 * Shizuku mode, recorder down (design W3-G07 §3.2): one status read on the caller's worker thread into [ShizukuStatusCache], and
 * one always-on line each time the Shizuku cause changes:
 * `shizuku cause: <notice> (status=<s>, bindTimeouts=<n>, deathsAfterBind=<n>)`. Deduplicated by the cause key (notice and
 * status), never by time; the counts are printed, not keyed. Never on the main thread (binder pings and a file append).
 */
object ShizukuDownDiagnosis {

    private var lastKey: String? = null

    /** One tick's worth: read Shizuku's status, cache it, and say the cause when it changed. Shizuku mode only. */
    fun refresh(
        context: Context,
        readStatus: () -> ShizukuStatus? = { runCatching { com.baba.callvault.server.ShizukuStatusRead.statusFresh(context) }.getOrNull() },
        nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    ) {
        if (!inShizukuMode(context)) return
        // Dated when the read BEGAN (G07-B r2 L4): a read that started before Shizuku died cannot outdate the death's mark.
        // A failed read records nothing: the cache ages into unknown, which claims no cause.
        val takenAt = nowMs()
        readStatus()?.takeIf { it != ShizukuStatus.NOT_ANSWERING }?.let { ShizukuStatusCache.record(it, takenAt) } // unknown names no cause
        logCause(context, nowMs())
    }

    /** Writes the cause line when the cause key changed. [hint] is an event newer than any read (Shizuku just died). */
    fun logCause(context: Context, nowMs: Long = SystemClock.elapsedRealtime(), hint: CauseHint? = null) {
        val notice = ReadinessNoticeText.current(context, ready = RecorderConnection.isConnected, hint = hint)
        val line: SafeLine = lineIfChanged(notice, ShizukuStatusCache.fresh(nowMs), ShizukuRecorderHealth.counts()) ?: return
        runCatching { UsbDebuggingEvents.record(context, line) }
    }

    @Synchronized
    internal fun lineIfChanged(notice: ReadinessNotice, status: ShizukuStatus?, counts: ShizukuRecorderHealth.Counts): SafeLine? {
        val shown = status?.name ?: "unknown"
        val key = "${notice.name}/$shown"
        if (key == lastKey) return null
        lastKey = key
        return SafeLine.of(
            KeepAliveLines.SHIZUKU_CAUSE,
            Arg.code(notice),
            status?.let { Arg.code(it) } ?: KeepAliveArgs.tri(null),
            Arg.count(counts.bindTimeouts),
            Arg.count(counts.deathsAfterBind),
        )
    }

    /** The recorder is back: the next outage writes its cause line even when the cause is the same (G07-B r2 L3). */
    @Synchronized
    fun onRecorderUp() {
        lastKey = null
    }

    @Synchronized
    internal fun resetForTest() {
        lastKey = null
    }

    private fun inShizukuMode(context: Context) =
        runCatching { AppPreferences(context).getPrivilegedMode().needsShizuku }.getOrDefault(false)
}
