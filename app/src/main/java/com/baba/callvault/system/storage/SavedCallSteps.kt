/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.waveform.WaveformDrawWorker
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import kotlinx.coroutines.CancellationException

/**
 * The one after-save step every saved call that does not end on the normal call-end path goes through (G16 §2.1, N2-028, #193):
 * the waiting publisher (finished and cut-off), the cut-off rescue and G02-E's repaired copy.
 *
 * The catalog write stays with each caller; this never writes the catalog (L1). Each step runs on its own, a throwing step never
 * stops the next, and cancellation is rethrown. The Drive route is always LAST (L8): in Drive-only mode it removes the device copy
 * that transcription and the waveform still read. One always-on line says what each step did, with the file's safe name only.
 *
 * The normal call end stays in [AfterCallDecision] and the two capture paths (guard `AfterSaveSingleEntryTest`, fold: G15).
 */
object SavedCallSteps {

    enum class Kind { FINISHED, CUT_OFF, REPAIRED }

    /** What the health record and its notice need about a call that was cut off (or repaired after a cut). */
    data class CutFacts(
        val cutAt: Long,
        val savedInFull: Boolean = false,
        val ranOnSeconds: Int = 0,
        val appCall: Boolean = false,
        val crashed: Boolean = false,
        val savedMillis: Long = 0L,
    )

    /**
     * One saved call. [startedAt] is null when the only start known is the file's mtime (a recovered note, `started_from=mtime`):
     * it is then never matched to a call as if it were a recording start. [cut] is set exactly when [kind] is CUT_OFF or REPAIRED.
     */
    data class Saved(
        val name: String,
        val uri: Uri,
        val mimeType: String,
        val bytes: Long,
        val startedAt: Long?,
        val kind: Kind,
        val held: Boolean,
        val cut: CutFacts?,
        /** The length step: every saved call reads the length of its own audio once (BabApps #530), so the list never has to trust the call log's. */
        val storeLength: Boolean = true,
        /** The details file was already copied into every folder (G02-E2's repaired 2.5.1 copy): no second Drive copy is queued. */
        val sidecarAlreadyCopied: Boolean = false,
    )

    /** The steps on the phone; a seam for tests. Each one may throw. */
    interface Steps {
        fun routeSidecar(name: String)
        fun transcribe(name: String)
        fun waveform(name: String, uri: Uri)
        suspend fun storeLength(name: String, uri: Uri)
        fun recordHealth(saved: Saved)
        fun route(uri: Uri, name: String, mimeType: String)

        /** Whether a held call is routed to Drive before its answer. A seam: the real answer is the Settings switch. */
        fun backsUpWhileHeld(): Boolean = false
        fun ask(name: String)
        fun record(line: SafeLine)
    }

    /** Each step's result: `ok`, `-` (not for this kind), or `FAILED(<exception class>)`. */
    data class StepsReport(
        val results: Map<String, String>,
        /** The exception class of each step that failed. In the constructor, so a copy() or a rebuilt report still says FAILED, never "not for this kind". */
        val failedWith: Map<String, kotlin.reflect.KClass<*>> = emptyMap(),
    ) {
        fun line(saved: Saved, heldIgnored: Boolean): SafeLine = SafeLine.of(
            RescueLines.SAVED_STEPS_LINE, Arg.recording(saved.name), Arg.code(saved.kind), Arg.flag(saved.held && !heldIgnored),
            *STEP_ORDER.map { stepArg(it) }.toTypedArray(),
        )

        /** One step's result as a word: `ok`, `-` (also a step with no result), or `FAILED(<class>)` with the exception's class only. */
        private fun stepArg(step: String): Arg {
            val failed = failedWith[step]
            val result = results[step]
            return Arg.line(
                when {
                    failed != null -> SafeLine.of(RescueLines.SAVED_STEP_FAILED, Arg.cls(failed))
                    result == "ok" -> SafeLine.of(RescueLines.SAVED_STEP_OK)
                    else -> SafeLine.of(RescueLines.SAVED_STEP_SKIPPED)
                },
            )
        }
    }

    internal val STEP_ORDER = listOf("sidecar", "transcribe", "waveform", "length", "health", "route")

    suspend fun afterSaved(context: Context, saved: Saved): StepsReport = afterSaved(saved, PhoneSteps(context))

    /** T2: what each kind gets, in this order, the route last; the question (held FINISHED only) last of all, in a finally. */
    suspend fun afterSaved(saved: Saved, env: Steps): StepsReport {
        // Held needs extras, and only a FINISHED waiting call has them (WaitingPublisher). Anything else is logged and run as not held.
        val heldIgnored = saved.held && saved.kind != Kind.FINISHED
        if (heldIgnored) env.record(SafeLine.of(RescueLines.SAVED_STEPS_HELD_IGNORED, Arg.code(saved.kind)))
        val held = saved.held && !heldIgnored
        // A held call is backed up at once only with "Back up waiting calls right away" on; its transcription always waits (BabApps #548).
        val backsUp = held && env.backsUpWhileHeld()
        val cut = saved.kind != Kind.FINISHED
        val results = LinkedHashMap<String, String>()
        val failedWith = LinkedHashMap<String, kotlin.reflect.KClass<*>>()
        suspend fun step(name: String, wanted: Boolean, block: suspend () -> Unit) {
            if (!wanted) { results[name] = "-"; return }
            results[name] = try {
                block()
                "ok"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // round 2, L3: an Error (OOM) is not a step's failure; it propagates
                failedWith[name] = e::class
                "FAILED(${e.javaClass.simpleName})"
            }
        }
        try {
            step("sidecar", (!held || backsUp) && !saved.sidecarAlreadyCopied) { env.routeSidecar(saved.name) }
            step("transcribe", !held) { env.transcribe(saved.name) }
            step("waveform", true) { env.waveform(saved.name, saved.uri) }
            step("length", saved.storeLength) { env.storeLength(saved.name, saved.uri) }
            step("health", cut) { env.recordHealth(saved) }
            step("route", !held || backsUp) { env.route(saved.uri, saved.name, saved.mimeType) }
        } finally {
            if (held) {
                try {
                    env.ask(saved.name)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    results["ask"] = "FAILED(${e.javaClass.simpleName})"
                    failedWith["ask"] = e::class
                }
            }
            val report = StepsReport(results, failedWith.toMap())
            com.baba.callvault.utils.runCatchingSuspend { env.record(report.line(saved, heldIgnored)) }
        }
        return StepsReport(results, failedWith.toMap())
    }

    /** The real steps. */
    class PhoneSteps(private val context: Context) : Steps {
        override fun routeSidecar(name: String) =
            StorageRouter.routeSidecar(context, name, MetadataSidecar.sidecarNameFor(name), "application/json")

        override fun transcribe(name: String) = TranscriptionScheduler.transcribeAfterCallIfEnabled(context, name)

        override fun waveform(name: String, uri: Uri) = WaveformDrawWorker.enqueue(context, name, uri)

        override suspend fun storeLength(name: String, uri: Uri) = FinishedCallLength.store(context, name, uri)

        override fun recordHealth(saved: Saved) {
            val c = saved.cut ?: return
            CutOffRescueWorker.recordSaved(
                context, saved.name, saved.startedAt, c.cutAt, c.savedInFull, c.ranOnSeconds, c.appCall, c.crashed, c.savedMillis,
            )
        }

        override fun route(uri: Uri, name: String, mimeType: String) {
            AfterCallDecision.routeAtCallEnd(context, uri, name, mimeType, isHeld = AfterCallDecisions.peek(context, name) != null)
        }

        override fun backsUpWhileHeld(): Boolean = AfterCallDecision.backsUpWhileHeld(context)

        override fun ask(name: String) = AfterCallDecision.ask(context, name)

        override fun record(line: SafeLine) = CallEndLog.record(context, line)
    }
}
