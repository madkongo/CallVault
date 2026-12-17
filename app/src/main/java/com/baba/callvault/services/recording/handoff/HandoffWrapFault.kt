/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.content.Context
import android.os.Build
import com.baba.callvault.BuildConfig
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One device-local mark. A change to either build makes the old value inert. */
@DurablePrefs(offMain = "HandoffReceiver.drainAndRebuild reports after native returns on cv-handoff-drain")
internal class HandoffWrapFault(
    fingerprint: String,
    version: Int,
    read: () -> String?,
    private val save: (String) -> Boolean,
    private val log: (SafeLine) -> Unit,
) {
    private val stamp = "$version:$fingerprint"
    private val marked = MutableStateFlow(
        runCatching { read() == stamp }.getOrElse {
            log(SafeLine.of(MiscLines.HO_WRAP_READ_FAILED))
            false
        },
    )
    val active: StateFlow<Boolean> get() = marked

    fun report(g: HandoffGeometry, stats: AudioHandoffNative.DrainStats) {
        val fault = stats.overrunEvents == 0L && !stats.hasLoss &&
            stats.badEdges in 5L..stats.qualifiedEdges && stats.qualifiedEdges <= 10L
        val outcome = when {
            !fault -> MiscLines.HO_WRAP_NORMAL
            marked.value -> MiscLines.HO_WRAP_DIRECT
            runCatching { save(stamp) }.getOrDefault(false) -> {
                // A failed commit can still change the in-process preference cache.
                // Publish only a successful write to the engine and the settings row.
                marked.value = true
                MiscLines.HO_WRAP_DIRECT
            }
            else -> MiscLines.HO_WRAP_WRITE_FAILED
        }
        log(SafeLine.of(MiscLines.HO_WRAP, Arg.bytes(g.cblkSize.toLong()), Arg.count(g.wrapFrames),
            Arg.bytes(g.candidateOffset), Arg.flag(g.derived), Arg.count(g.dataOff),
            Arg.count(stats.badEdges.toInt()), Arg.count(stats.qualifiedEdges.toInt()), Arg.line(SafeLine.of(outcome))))
    }

    companion object {
        private val current = AtomicReference<HandoffWrapFault?>()
        private const val KEY = "affected_build"

        fun get(context: Context): HandoffWrapFault {
            current.get()?.let { return it }
            val app = context.applicationContext
            fun prefs() = app.getSharedPreferences("handoff_wrap", Context.MODE_PRIVATE)
            val store = HandoffWrapFault(Build.FINGERPRINT, BuildConfig.VERSION_CODE,
                { prefs().getString(KEY, null) },
                { prefs().edit().putString(KEY, it).commit() },
                { CallEndLog.record(app, it) })
            current.compareAndSet(null, store)
            return current.get() ?: store
        }
    }
}
