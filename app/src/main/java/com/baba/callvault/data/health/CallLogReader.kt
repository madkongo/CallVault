/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import android.os.CancellationSignal
import android.provider.CallLog
import com.baba.callvault.ProcessScope
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reads answered calls out of the system call log for [CallGapDetector].
 *
 * Never throws and never partially reports: any failure — missing permission, a provider that throws,
 * a null cursor — yields an empty list, which the detector turns into zero gaps. A check that could not
 * run must not render as a failure.
 */
object CallLogReader {

    private const val TAG = "CV:CallLogReader"

    fun entriesSince(context: Context, watermark: Long): List<CallLogEntry> {
        if (!PermissionChecks.hasCallLogPermission(context)) {
            AppLogger.i(TAG, "No call-log permission; the setup sweep claims nothing this time")
            return emptyList()
        }
        return entriesSinceOrNull(context, watermark) ?: emptyList()
    }

    /**
     * [entriesSince] for a caller that must tell "no calls" from "could not read": null on a missing permission, a
     * failed query or a null cursor. A claim built on the log (the orphan's "saved in full") must not read a failure as
     * an empty log.
     */
    fun entriesSinceOrNull(context: Context, watermark: Long): List<CallLogEntry>? {
        if (!PermissionChecks.hasCallLogPermission(context)) return null
        return runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME, CallLog.Calls._ID),
                "${CallLog.Calls.DATE} > ?",
                arrayOf(watermark.toString()),
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val type = cursor.getInt(2)
                        if (type != CallLog.Calls.INCOMING_TYPE && type != CallLog.Calls.OUTGOING_TYPE) continue
                        add(
                            CallLogEntry(
                                startedAt = cursor.getLong(0),
                                durationSeconds = cursor.getLong(1),
                                isIncoming = type == CallLog.Calls.INCOMING_TYPE,
                                label = cursor.getString(3)?.takeIf { it.isNotBlank() },
                                rowId = cursor.getLong(4),
                            )
                        )
                    }
                }
            }
        }.getOrElse { e ->
            AppLogger.w(TAG, "Call log unreadable (${e.message}); the setup sweep claims nothing this time")
            null
        }
    }

    /** Why [entriesBetween] could not say what the log holds. Every one of them means UNKNOWN, never "no calls". */
    enum class WindowUnknown { NO_PERMISSION, TIMED_OUT, FAILED }

    /** What a bounded window read found: the rows (and whether the row cap cut them), or that it could not tell. */
    sealed interface WindowRead {
        data class Rows(val entries: List<CallLogEntry>, val capped: Boolean) : WindowRead
        /** [cause] is the failure behind [why] when there was one (its class and first frame go to the always-on line); null for a missing permission or a null cursor. */
        data class Unknown(val why: WindowUnknown, val cause: Throwable? = null) : WindowRead
    }

    /**
     * The incoming and outgoing calls (the number and its presentation too, for the user's per-number rules; held in memory for that one judgement)
     * that started strictly between [afterMs] and [beforeMs], newest first, for a caller that must tell "no
     * calls" from "could not read" (the missed-before-unlock count). Bounded twice: the query is cancelled at [timeoutMs] (a provider that
     * never answers is TIMED_OUT, and its query is cancelled, not left running), and the read stops after [maxRows] rows, saying so in
     * [WindowRead.Rows.capped]. Never throws. A timeout, a throw, a null cursor and a missing permission are all UNKNOWN.
     * Off the main thread: the query blocks.
     */
    fun entriesBetween(context: Context, afterMs: Long, beforeMs: Long, maxRows: Int, timeoutMs: Long): WindowRead {
        if (!PermissionChecks.hasCallLogPermission(context)) return WindowRead.Unknown(WindowUnknown.NO_PERMISSION)
        val signal = CancellationSignal()
        val timedOut = AtomicBoolean(false)
        val timer = ProcessScope.scope.launch {
            delay(timeoutMs)
            timedOut.set(true)
            signal.cancel()
        }
        return try {
            val read = context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME, CallLog.Calls._ID,
                    CallLog.Calls.NUMBER, CallLog.Calls.NUMBER_PRESENTATION,
                ),
                // Only answered-call types are asked for, so a storm of missed, rejected or blocked rows cannot use up the row cap.
                "${CallLog.Calls.DATE} > ? AND ${CallLog.Calls.DATE} < ? AND ${CallLog.Calls.TYPE} IN (${CallLog.Calls.INCOMING_TYPE}, ${CallLog.Calls.OUTGOING_TYPE})",
                arrayOf(afterMs.toString(), beforeMs.toString()),
                "${CallLog.Calls.DATE} DESC",
                signal,
            )?.use { cursor -> readRows(cursor, maxRows) }
            read ?: WindowRead.Unknown(WindowUnknown.FAILED)
        } catch (e: Exception) {
            when {
                // Our own cancellation at the deadline is the only thing called a timeout; any other failure keeps its class, even one that
                // arrives after the timer fired (a cancelled query can also fail for another reason).
                timedOut.get() && e is android.os.OperationCanceledException -> WindowRead.Unknown(WindowUnknown.TIMED_OUT)
                // The provider refused the read: the permission went between the check above and the query.
                e is SecurityException -> WindowRead.Unknown(WindowUnknown.NO_PERMISSION, e)
                else -> WindowRead.Unknown(WindowUnknown.FAILED, e)
            }
        } finally {
            timer.cancel()
        }
    }

    private fun readRows(cursor: android.database.Cursor, maxRows: Int): WindowRead.Rows {
        var rowsRead = 0
        var capped = false
        val entries = buildList {
            while (cursor.moveToNext()) {
                if (++rowsRead > maxRows) { capped = true; break }
                val type = cursor.getInt(2)
                if (type != CallLog.Calls.INCOMING_TYPE && type != CallLog.Calls.OUTGOING_TYPE) continue
                add(
                    CallLogEntry(
                        startedAt = cursor.getLong(0),
                        durationSeconds = cursor.getLong(1),
                        isIncoming = type == CallLog.Calls.INCOMING_TYPE,
                        label = cursor.getString(3)?.takeIf { it.isNotBlank() },
                        rowId = cursor.getLong(4),
                        number = cursor.getString(5)?.takeIf { it.isNotBlank() },
                        presentation = cursor.getInt(6),
                    )
                )
            }
        }
        return WindowRead.Rows(entries, capped)
    }
}
