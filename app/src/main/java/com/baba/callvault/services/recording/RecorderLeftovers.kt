/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import androidx.core.content.edit
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderCrashLog
import com.baba.callvault.server.RecorderDiagnostics
import com.baba.callvault.server.RecorderStartupTrace
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the recorder knows and the app did not see, read once on every fresh recorder binder (BabApps #701): a crash after the recorder had started
 * ([RecorderCrashLog]). It goes to the always-on decisions file.
 *
 * It runs on a pool thread, the read is bounded to [READ_CAP_MS], and nothing is read while a call is up, so no call waits for it. What was told is
 * remembered by its time in a preference, saved AFTER the line: a lost save repeats a line, it never hides one.
 */
internal object RecorderLeftovers {
    private const val READ_CAP_MS = 1_000L
    private const val MS_PER_SECOND = 1_000L
    private const val BOOT_ID_FILE = "/proc/sys/kernel/random/boot_id"
    private const val PREFS = "recorder_leftovers"
    private const val KEY_CRASH_AT = "crash_told_at"

    private val unreadableTold = AtomicBoolean(false)

    fun read(
        context: Context,
        service: IRecorderService,
        callUp: () -> Boolean = { runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(true) },
        now: () -> Long = System::currentTimeMillis,
    ) {
        if (callUp()) return
        tellCrash(context, service, now())
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The recorder's answer; null when it gave none in time, which is said once per read. */
    private fun ask(context: Context, block: () -> String): String? {
        val answer = BoundedCall.run(BoundedName.LEFTOVER_READ, READ_CAP_MS, log = { AppLogger.w(TAG, it.render()) }) { block() }
        if (answer is BoundedResult.Done) return answer.value
        CallEndLog.record(context, SafeLine.of(RecorderLines.LEFTOVER_NO_ANSWER))
        return null
    }

    private fun tellCrash(context: Context, service: IRecorderService, nowMs: Long) {
        val text = ask(context) { service.diagnosticDump(RecorderCrashLog.DUMP_KEY, null).orEmpty() } ?: return
        if (text.isBlank()) return
        val crash = RecorderCrashLog.parse(text)
        if (crash == null) {
            if (unreadableTold.compareAndSet(false, true)) CallEndLog.record(context, SafeLine.of(RecorderLines.CRASH_UNREADABLE))
            return
        }
        if (prefs(context).getLong(KEY_CRASH_AT, 0L) == crash.epochMs) return
        val failure = RecorderDiagnostics.typed(service, crash.failure, context.applicationInfo?.sourceDir).firstOrNull() ?: return
        val bootId = runCatching { File(BOOT_ID_FILE).readText().trim() }.getOrNull()
        val boot = RecorderStartupTrace.BootFact.of(crash.bootId, bootId, crash.epochMs, nowMs - android.os.SystemClock.elapsedRealtime())
        val age = Arg.seconds(maxOf(0L, nowMs - crash.epochMs) / MS_PER_SECOND)
        CallEndLog.decision(context, SafeLine.of(RecorderLines.CRASH_AFTER_START, Arg.line(failure), age, Arg.code(boot)))
        prefs(context).edit { putLong(KEY_CRASH_AT, crash.epochMs) }
    }

    internal fun forgetForTest() = unreadableTold.set(false)

    private const val TAG = "CV:Leftovers"
}
