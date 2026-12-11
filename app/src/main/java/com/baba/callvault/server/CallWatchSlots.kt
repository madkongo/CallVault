/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import com.baba.callvault.server.callwatch.CallWatchHost
import com.baba.callvault.server.callwatch.CallWatchPort
import com.baba.callvault.server.callwatch.WatchHostMode

/**
 * The nine call-watch AIDL slots (design 2026-12-10 §5.9, first+53..first+61), between the generated stub and [RecorderServiceImpl], so
 * the watch adds no lines to that file. Each slot forwards to [callWatch]; nothing runs until the app's first armCallWatch.
 */
abstract class CallWatchSlots : IRecorderService.Stub() {
    /** The existing startRecording2 path; the started capture's finish id, or null when the latch was busy or the start was refused. */
    protected abstract fun startForWatch(
        source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?,
        onResult: com.baba.callvault.server.callwatch.StartResult?,
    ): Long?

    /** Any capture the watch must never open beside (review H2): the latch, or a handoff record the recorder holds for the app. */
    protected abstract fun watchBusyNow(): Boolean

    /** The capture stop itself (the legacy stopRecording minus the call watch's refusal). */
    protected abstract fun stopForWatch()

    /**
     * Fix round 2 N3: the latch is held by the call watch's own capture. Set under the capture gate by [startForWatch], cleared by an app
     * start and by a stop that tears a capture down; read under the same gate by the handoff delivery, together with the latch.
     */
    @Volatile protected var watchClaimed = false

    protected open val callWatch: CallWatchPort by lazy {
        val mode = when {
            this is RecorderUserService -> WatchHostMode.SHIZUKU
            android.os.Process.myUid() == 0 -> WatchHostMode.ROOT
            else -> WatchHostMode.STANDALONE
        }
        CallWatchHost(
            mode, com.baba.callvault.BuildConfig.APPLICATION_ID, AppStartBinderSender::packageManagerForWatch,
            // An unreadable state is busy: the watch then opens nothing (never a second VOICE_CALL capture on a guess).
            recorderBusy = { runCatching { watchBusyNow() }.getOrDefault(true) },
            startCapture = { source, codec, bitRate, out, journal, onResult -> startForWatch(source, codec, bitRate, out, journal, onResult) },
            stopCapture = { stopForWatch() },
        )
    }

    override fun armCallWatch(spares: Array<ParcelFileDescriptor>?, policy: String?): String = callWatch.arm(spares, policy)
    override fun disarmCallWatch(why: String?): String = callWatch.disarm(why)
    override fun startRecording3(source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?, callKey: Long): String =
        callWatch.startRecording3(callKey) { startForWatch(source, codec, bitRate, outFd, journalFd, null) }
    override fun stopRecording2(sessionId: String?): String = callWatch.stopRecording2(sessionId) { stopForWatch() }
    override fun noteCallDecision(callKey: Long, decision: String?) = callWatch.noteCallDecision(callKey, decision)
    override fun callWatchSession(): String = callWatch.sessions()
    override fun adoptSession(id: String?): android.os.Bundle = callWatch.adopt(id)
    override fun discardWatchSession(id: String?): String = callWatch.discard(id)
    override fun listSpares(): String = callWatch.spares()

    /** Review M1: the legacy paths (stop, handoff start, dump) never fail because the watch could not be built; [fallback] is today's branch. */
    protected inline fun <T> watchSafe(fallback: T, block: () -> T): T = try { block() } catch (e: Throwable) {
        // Fix round 2 M1: Throwable, so an Error in the lazy build (LinkageError, ExceptionInInitializerError) cannot break the legacy paths.
        com.baba.callvault.utils.AppLogger.w("CV:CallWatch", "call watch unavailable: ${e.javaClass.simpleName}")
        fallback
    }
}
