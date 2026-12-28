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
    @Volatile private var choice = runCatching { read() }.getOrElse {
        log(SafeLine.of(MiscLines.HO_WRAP_READ_FAILED))
        null
    }
    private val marked = MutableStateFlow(choice == stamp)
    val active: StateFlow<Boolean> get() = marked

    // Distinguish a learned offset from the original direct mark, in the same preference.
    private fun candidateKey(g: HandoffGeometry) =
        "pcm:$stamp:${g.wrapFrames}:${g.frameSize}:${g.sampleRate}:${g.trialOffset}"

    fun prefers(g: HandoffGeometry): Boolean =
        g.trialOffset != g.dataOff && choice == candidateKey(g)

    private fun decision(g: HandoffGeometry, stats: AudioHandoffNative.DrainStats): String? {
        if (stats.overrunEvents != 0L || stats.hasLoss) return null
        if (!stats.usedCandidate) {
            return stamp.takeIf { stats.badEdges in 5L..stats.qualifiedEdges && stats.qualifiedEdges <= 10L }
        }
        val total = stats.candidateEdges
        val bad = stats.candidateBad
        if (g.trialOffset == g.dataOff || total !in 0L..10L || bad !in 0L..total) return null
        return when {
            total == 10L && bad <= 1L -> candidateKey(g)
            total == 10L || bad >= 5L -> stamp
            else -> null
        }
    }

    private fun remember(next: String?): MiscLines {
        if (next == null) return MiscLines.HO_WRAP_NORMAL
        if (marked.value) return MiscLines.HO_WRAP_DIRECT
        if (next != choice) {
            // A failed commit can still change the preference cache. Publish only on success.
            if (!runCatching { save(next) }.getOrDefault(false)) return MiscLines.HO_WRAP_WRITE_FAILED
            choice = next
            marked.value = next == stamp
        }
        return if (next == stamp) MiscLines.HO_WRAP_DIRECT else MiscLines.HO_WRAP_PREFERRED
    }

    fun report(g: HandoffGeometry, stats: AudioHandoffNative.DrainStats) {
        val outcome = remember(decision(g, stats))
        val offset = if (stats.usedCandidate) g.trialOffset else g.dataOff
        log(SafeLine.of(MiscLines.HO_WRAP, Arg.bytes(g.cblkSize.toLong()), Arg.count(g.wrapFrames),
            Arg.bytes(g.candidateOffset), Arg.flag(stats.usedCandidate), Arg.count(offset),
            Arg.count(stats.badEdges.toInt()), Arg.count(stats.qualifiedEdges.toInt()),
            Arg.count(stats.candidateBad.toInt()), Arg.count(stats.candidateEdges.toInt()),
            Arg.line(SafeLine.of(outcome))))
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
