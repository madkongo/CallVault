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
    protected abstract fun startForWatch(source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?): Long?

    /** The capture stop itself (the legacy stopRecording minus the call watch's refusal). */
    protected abstract fun stopForWatch()

    protected open val callWatch: CallWatchPort by lazy {
        val mode = when {
            this is RecorderUserService -> WatchHostMode.SHIZUKU
            android.os.Process.myUid() == 0 -> WatchHostMode.ROOT
            else -> WatchHostMode.STANDALONE
        }
        CallWatchHost(
            mode, com.baba.callvault.BuildConfig.APPLICATION_ID, AppStartBinderSender::packageManagerForWatch,
            recorderBusy = { runCatching { isRecording() }.getOrDefault(false) },
            startCapture = { source, codec, bitRate, out, journal -> startForWatch(source, codec, bitRate, out, journal) },
            stopCapture = { stopForWatch() },
        )
    }

    override fun armCallWatch(spares: Array<ParcelFileDescriptor>?, policy: String?): String = callWatch.arm(spares, policy)
    override fun disarmCallWatch(why: String?): String = callWatch.disarm(why)
    override fun startRecording3(source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?, callKey: Long): String =
        callWatch.startRecording3(callKey) { startForWatch(source, codec, bitRate, outFd, journalFd) }
    override fun stopRecording2(sessionId: String?): String = callWatch.stopRecording2(sessionId) { stopForWatch() }
    override fun noteCallDecision(callKey: Long, decision: String?) = callWatch.noteCallDecision(callKey, decision)
    override fun callWatchSession(): String = callWatch.sessions()
    override fun adoptSession(id: String?): android.os.Bundle = callWatch.adopt(id)
    override fun discardWatchSession(id: String?): String = callWatch.discard(id)
    override fun listSpares(): String = callWatch.spares()
}
