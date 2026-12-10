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
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.util.WeakHashMap

/**
 * What a recorder is sent with a start (BabApps #561). [APPEND] is the journal as opened (O_APPEND); [NO_APPEND] is the same fd with
 * O_APPEND cleared and the offset at its end (the recorder writes the journal sequentially through one stream, so the bytes land where
 * they would have); [NONE] is the old start method with no journal, as 2.5.1 sent. Ordered: a ladder only ever goes down.
 */
internal enum class JournalRung(val tried: RecorderLines, val sent: RecorderLines) {
    APPEND(RecorderLines.RS_RUNG_APPEND, RecorderLines.RS_RUNG_APPEND),
    NO_APPEND(RecorderLines.RS_RUNG_NO_APPEND, RecorderLines.RS_SENT_NO_APPEND),
    NONE(RecorderLines.RS_RUNG_NONE, RecorderLines.RS_SENT_NONE),
}

/**
 * The rung a recorder took, per binder (#561), like [RecorderApiLevel]: a relaunched recorder is another binder and starts at the top
 * again. Written only after a lower rung REACHED the recorder, so a fault that is not the journal's never strips the journal.
 */
internal object JournalRefused {
    private val rungs = WeakHashMap<IBinder, JournalRung>()

    fun rungFor(binder: IBinder): JournalRung = synchronized(rungs) { rungs[binder] } ?: JournalRung.APPEND

    fun isRemembered(binder: IBinder): Boolean = synchronized(rungs) { binder in rungs }

    fun remember(binder: IBinder, rung: JournalRung) = synchronized(rungs) { rungs[binder] = rung }

    internal fun clearForTest() = synchronized(rungs) { rungs.clear() }
}

/** Clears O_APPEND on the journal fd and puts its offset at the end. True only when a read-back shows the flag gone. Never throws. */
internal object JournalAppend {
    fun drop(pfd: ParcelFileDescriptor): Boolean = try {
        val fd = pfd.fileDescriptor
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        Os.fcntlInt(fd, OsConstants.F_SETFL, flags and OsConstants.O_APPEND.inv())
        Os.lseek(fd, 0L, OsConstants.SEEK_END)
        (Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_APPEND) == 0
    } catch (e: ErrnoException) {
        false
    } catch (e: RuntimeException) {
        false
    }
}

/**
 * BabApps #561: a start whose transaction failed in the binder (DeadObjectException "Transaction failed on small parcel") goes one rung
 * down, and only while the recorder still answers AND positively says it is not capturing: a failed transaction was never delivered,
 * and a failed REPLY to a delivered start would show as a running capture here, so a further start never runs beside a capture. An
 * unreadable answer is unknown and stops the ladder. At most three starts; the last failure is thrown as before. Every step is said.
 */
internal object JournalLadder {
    fun <T> start(
        svc: IRecorderService,
        journalFd: ParcelFileDescriptor,
        dropAppend: (ParcelFileDescriptor) -> Boolean,
        log: (SafeLine) -> Unit,
        withJournal: (ParcelFileDescriptor) -> T,
        without: () -> T,
        started: (T) -> Boolean,
    ): T {
        val binder = svc.asBinder()
        val first = JournalRefused.rungFor(binder)
        var rung = first
        var learned = false // only a rung reached after a binder failure is evidence about this recorder
        if (first != JournalRung.APPEND) log(SafeLine.of(RecorderLines.RS_JOURNAL_REMEMBERED, Arg.line(SafeLine.of(first.sent))))
        if (rung == JournalRung.NO_APPEND && !dropAppend(journalFd)) {
            log(SafeLine.of(RecorderLines.RS_JOURNAL_APPEND_NOT_CLEARED))
            rung = JournalRung.NONE
        }
        while (true) {
            val out = try {
                if (rung == JournalRung.NONE) {
                    runCatching { journalFd.close() } // unused from here; the caller's close is idempotent
                    without()
                } else {
                    withJournal(journalFd)
                }
            } catch (e: RemoteException) {
                rung = below(svc, rung, first, journalFd, dropAppend, log, e) ?: throw e
                learned = true
                continue
            }
            if (learned) {
                JournalRefused.remember(binder, rung)
                log(SafeLine.of(RecorderLines.RS_JOURNAL_RUNG_WORKED, Arg.line(SafeLine.of(rung.tried)), Arg.flag(started(out))))
            }
            return out
        }
    }

    /** The next rung, or null to throw: the last rung failed, or the recorder does not answer, captures, or cannot say. */
    private fun below(
        svc: IRecorderService, rung: JournalRung, first: JournalRung, journalFd: ParcelFileDescriptor,
        dropAppend: (ParcelFileDescriptor) -> Boolean, log: (SafeLine) -> Unit, e: RemoteException,
    ): JournalRung? {
        if (rung == JournalRung.NONE) {
            if (first != JournalRung.NONE) log(SafeLine.of(RecorderLines.RS_JOURNAL_RETRY_FAILED, Arg.cls(e)))
            return null
        }
        whyNoRetry(svc)?.let { why ->
            log(SafeLine.of(RecorderLines.RS_JOURNAL_NO_RETRY, Arg.line(SafeLine.of(rung.tried)), Arg.cls(e), Arg.line(SafeLine.of(why))))
            return null
        }
        val next = if (rung == JournalRung.APPEND) JournalRung.NO_APPEND else JournalRung.NONE
        log(SafeLine.of(RecorderLines.RS_JOURNAL_RUNG_FAILED, Arg.line(SafeLine.of(rung.tried)), Arg.cls(e), Arg.line(SafeLine.of(next.tried))))
        if (next == JournalRung.NO_APPEND && !dropAppend(journalFd)) {
            log(SafeLine.of(RecorderLines.RS_JOURNAL_APPEND_NOT_CLEARED))
            return JournalRung.NONE
        }
        return next
    }

    /** Null when a further start is safe: the binder answers a ping and the recorder positively says no capture is running. */
    internal fun whyNoRetry(svc: IRecorderService): RecorderLines? {
        if (!runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) return RecorderLines.RS_WHY_NOT_ANSWERING
        val capturing = try {
            svc.isRecording()
        } catch (e: RemoteException) {
            null
        } catch (e: RuntimeException) {
            null
        } ?: return RecorderLines.RS_WHY_UNREADABLE
        return if (capturing) RecorderLines.RS_WHY_CAPTURING else null
    }
}
