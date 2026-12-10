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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.util.WeakHashMap

/**
 * Recorders that did not take a start with the journal fd (BabApps #561), per binder like [RecorderApiLevel]: a relaunched recorder
 * is another binder and is sent the journal again. Written only after the start WITHOUT the journal reached the recorder, so a fault
 * that is not the journal's never strips the journal.
 */
internal object JournalRefused {
    private val refused = WeakHashMap<IBinder, Unit>()

    fun isRemembered(binder: IBinder): Boolean = synchronized(refused) { binder in refused }

    fun remember(binder: IBinder) = synchronized(refused) { refused[binder] = Unit }

    internal fun clearForTest() = synchronized(refused) { refused.clear() }
}

/**
 * BabApps #561: a start with the journal whose transaction failed in the binder ("Transaction failed on small parcel": Samsung One UI 9
 * and the OP12 refuse to pass an O_APPEND app-file fd to the shell uid; JournalFiles now opens the journal without O_APPEND) is tried
 * ONCE without the journal, and only while the recorder answers a ping AND positively says it is not capturing: a failed transaction was
 * never delivered, and a failed REPLY to a delivered start shows as a running capture here, so a second start never runs beside a
 * capture. An unreadable answer is unknown and stops there. The last failure is thrown as before. Every step is said.
 */
internal object JournalLadder {
    fun <T> start(
        svc: IRecorderService,
        journalFd: ParcelFileDescriptor,
        log: (SafeLine) -> Unit,
        withJournal: (ParcelFileDescriptor) -> T,
        without: () -> T,
        started: (T) -> Boolean,
    ): T {
        val binder = svc.asBinder()
        if (JournalRefused.isRemembered(binder)) {
            log(SafeLine.of(RecorderLines.RS_JOURNAL_REMEMBERED))
            runCatching { journalFd.close() } // unused; the caller's close is idempotent
            return without()
        }
        try {
            return withJournal(journalFd)
        } catch (e: RemoteException) {
            whyNoRetry(svc)?.let { why ->
                log(SafeLine.of(RecorderLines.RS_JOURNAL_NO_RETRY, Arg.cls(e), Arg.line(SafeLine.of(why))))
                throw e
            }
            log(SafeLine.of(RecorderLines.RS_JOURNAL_RUNG_FAILED, Arg.cls(e)))
        }
        runCatching { journalFd.close() }
        val out = try {
            without()
        } catch (e: RemoteException) {
            log(SafeLine.of(RecorderLines.RS_JOURNAL_RETRY_FAILED, Arg.cls(e)))
            throw e
        }
        JournalRefused.remember(binder)
        log(SafeLine.of(RecorderLines.RS_JOURNAL_RUNG_WORKED, Arg.flag(started(out))))
        return out
    }

    /** Null when a second start is safe: the binder answers a ping and the recorder positively says no capture is running. */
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
