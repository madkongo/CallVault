/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.services.recording.OrphanRecorderSession
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.SafeLine

/**
 * [StaleDaemonClearing]'s environment for a Shizuku bind (W3-G05 §14.3, H5): the launcher's own spare rule, with the standalone
 * launcher's shell reads and kill left out.
 *
 * - `staging`, `inCall`, `orphanCallEnded`, `spareAllowed` and `noteSpared` are the launcher's calls ([RecorderServerLauncher.stagingFacts],
 *   [OrphanRecorderSession], [SpareMemory.shared]).
 * - `probeOutput()` is null: the app has no process scan without a binder, so [StaleDaemonPolicy.decide] rests on the staging file
 *   and the call state, as it does for a scan that failed.
 * - `kill()` does nothing: a Shizuku bind of another version is replaced by Shizuku itself, through the host's `destroy()`, which
 *   finalises a recording. Sparing is the only thing this env decides.
 */
internal class ShizukuSpareEnv(private val context: Context) : StaleDaemonClearing.Env {
    override fun staging(): StaleDaemonClearing.Staging = RecorderServerLauncher.stagingFacts(context)
    override fun watchSpares(): StaleDaemonClearing.WatchSpares = RecorderServerLauncher.watchSpareFacts(context)
    override fun inCall(): Boolean? = RecorderServerLauncher.callUpByAudioMode(context, SetupTag.RECORDER_BACKEND)
    override fun probeOutput(): String? = null
    override fun kill() = Unit
    override fun log(line: SafeLine) = SetupLog.i(SetupTag.RECORDER_BACKEND, line)
    override fun warn(line: SafeLine) = SetupLog.w(SetupTag.RECORDER_BACKEND, line)
    override fun spareAllowed(inCall: Boolean?) = SpareMemory.shared.stillAllowed(SystemClock.elapsedRealtime(), inCall)
    override fun orphanCallEnded(): Boolean = OrphanRecorderSession.sessionCallEnded(context)
    override fun noteSpared() = SpareMemory.shared.noteSpared(SystemClock.elapsedRealtime())
}
