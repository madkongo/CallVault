/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.LibraryWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** What started a run (G10 §0). */
enum class RunKind {
    TAP, AFTER_CALL, SWEEP, CLIP, SUMMARY;

    companion object {
        /** The kinds a recording's transcription Stop reaches: never a summary or a clip (r2 M3). */
        val TRANSCRIPTION: Set<RunKind> = setOf(TAP, AFTER_CALL, SWEEP)
        val ALL: Set<RunKind> = entries.toSet()
    }
}

/** Which engine a run drives. Decides which native flag, if any, mirrors its interrupt. */
enum class RunEngine { ON_DEVICE, CLOUD, LLAMA }

/** What the run yields to (G10-C produces these; A only carries them). */
enum class YieldReason { CALL, HOT, SAVER }

/**
 * Why a run was told to stop. Sticky on its [RunToken], and never downgraded: `Delete > UserStop > SystemStop > Yield`.
 * Only [Delete] and [UserStop] are terminal; a system stop or a yield always leaves the run resumable (H5).
 */
sealed class Interrupt(internal val rank: Int) {
    /** The recording (RECORDING) or its text (TEXT) was deleted. The scope is for wording only. */
    data class Delete(val scope: Scope) : Interrupt(RANK_DELETE) {
        enum class Scope { RECORDING, TEXT }
    }

    /** A Stop button. */
    data object UserStop : Interrupt(RANK_USER_STOP)

    /** Android, WorkManager, a lost constraint, a kick, or a native abort nobody asked for. Never a user action. */
    data class SystemStop(val reason: String) : Interrupt(RANK_SYSTEM_STOP)

    data class Yield(val reason: YieldReason) : Interrupt(RANK_YIELD)

    val isTerminal: Boolean get() = this is Delete || this is UserStop

    /** For always-on lines: a code, never a name. */
    val code: String get() = when (this) {
        is Delete -> "Delete(${scope.name})"
        UserStop -> "UserStop"
        is SystemStop -> "SystemStop($reason)"
        is Yield -> "Yield(${reason.name})"
    }

    /** [code] as a typed line, for always-on lines: a code, never a name. */
    fun codeLine(): SafeLine = when (this) {
        is Delete -> SafeLine.of(LibraryLines.INTERRUPT_DELETE, Arg.code(scope))
        UserStop -> SafeLine.of(LibraryLines.INTERRUPT_USER_STOP)
        is SystemStop -> SafeLine.of(LibraryLines.INTERRUPT_SYSTEM_STOP, LibraryWords.stopReason(reason))
        is Yield -> SafeLine.of(LibraryLines.INTERRUPT_YIELD, Arg.code(reason))
    }

    private companion object {
        const val RANK_DELETE = 4
        const val RANK_USER_STOP = 3
        const val RANK_SYSTEM_STOP = 2
        const val RANK_YIELD = 1
    }
}

/**
 * One engine entry: a tapped run, an after-call run, one sweep recording, a clip or a summary (H1).
 *
 * The token owns all of its run's control state. Nothing else in the app holds a stop, abort or yield flag, so a
 * second run can never clear the first run's Stop, and a delete reaches only the runs of THAT recording.
 *
 * [name] is the recording's real display name, held in memory only and never logged (use `CallEndLog.safeName`).
 * [runId] is random and persisted in `verify_pending` (r2 L1); [id] is a process counter for logs only.
 * [requestSeq] is the delete-stamp sequence read when the run was REQUESTED (§2.7); absent is 0 (r3 R3-2).
 *
 * Also a coroutine context element: the engines read the token of the run they are serving from their caller's context,
 * so the `Transcriber` seam keeps its shape and every engine entry is forced to come with one.
 */
class RunToken(
    val kind: RunKind,
    val name: String,
    val engine: RunEngine,
    val workId: UUID? = null,
    val requestSeq: Long = 0L,
    val requestSeqUnread: Boolean = false,
    val runId: Long = newRunId(),
) : AbstractCoroutineContextElement(Key) {

    val id: Long = counter.incrementAndGet()

    /** When the run claimed its recording; for logs only (§2.7). */
    val claimedAtElapsed: Long = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)

    /** Wall time the run was created (its request reached the runner): a ForgottenRecordings record older than this never parks it. */
    val requestedAtMs: Long = System.currentTimeMillis()

    private val state = AtomicReference<Interrupt?>(null)

    /** Which pass the engine is on, 1-based, and how many; 0 when unknown. For the interrupt lines only. */
    @Volatile var passIndex: Int = 0
    @Volatile var passCount: Int = 0

    /** How many passes of this run came from a checkpoint (G10 §4.4): > 0 means resumed, so its speed is not learned (M8). */
    @Volatile var resumedPasses: Int = 0

    /** The language TinyASR's "Detect automatically" heard, or null: the text is in it although the request named none. */
    @Volatile var detectedLanguage: String? = null

    val interrupt: Interrupt? get() = state.get()
    val isInterrupted: Boolean get() = state.get() != null
    val isTerminal: Boolean get() = state.get()?.isTerminal == true

    /**
     * Sets [x] unless an equal or stronger reason is already set, then mirrors it to the native flag when this run
     * holds that engine (under the handover lock, so a late interrupt never reaches the next holder, r2 M1).
     * Returns whether the token now carries [x].
     */
    fun interrupt(x: Interrupt): Boolean {
        while (true) {
            val current = state.get()
            if (current != null && current.rank >= x.rank) {
                handover()?.mirror(this)
                return false
            }
            if (state.compareAndSet(current, x)) break
        }
        handover()?.mirror(this)
        return true
    }

    internal fun handover(): NativeHandover? = when (engine) {
        RunEngine.ON_DEVICE -> EngineRuns.whisper
        RunEngine.LLAMA -> EngineRuns.llama
        RunEngine.CLOUD -> null
    }

    /** The pass position as `i/n`, for always-on lines. */
    val passLabel: String get() = if (passCount > 0) "$passIndex/$passCount" else "?/?"

    /** [passLabel] as a typed argument. */
    val passLabelArg: Arg
        get() = if (passCount > 0) Arg.line(SafeLine.of(LibraryLines.PASS_LABEL, Arg.count(passIndex), Arg.count(passCount)))
        else LibraryWords.word(LibraryLines.PASS_LABEL_UNKNOWN)

    override fun toString(): String = "RunToken(#$id, $kind, $engine, ${interrupt?.code ?: "clear"})"

    companion object Key : CoroutineContext.Key<RunToken> {
        private val counter = AtomicLong(0)
        private val random = SecureRandom()

        fun newRunId(): Long {
            var v: Long
            do { v = random.nextLong() } while (v == 0L)
            return v
        }

        /** The token of the run this coroutine serves, or null outside any run. */
        suspend fun current(): RunToken? = coroutineContext[Key]

        /** The token of the run this coroutine serves; an engine entered without one is a bug, so it fails fast. */
        suspend fun required(): RunToken =
            coroutineContext[Key] ?: error("an engine was entered without a run token (G10 §2.0)")
    }
}

/** The three operations on one native library's process-wide abort flag. A seam: JVM tests have no native library. */
interface NativeAbort {
    fun reset()
    fun request()
    fun wasSet(): Boolean
}

/**
 * One native library's holder and abort flag, made atomic by one small lock (r2 M1).
 *
 * - [begin]: inside the permit, sets the holder, clears the flag, and re-asserts the holder's own sticky interrupt.
 * - [end]: after the run's last native call, clears the holder (before the permit is released).
 * - [mirror]: writes the flag only while the interrupted token is the holder.
 *
 * So A's late interrupt can never reach B: it lands either before A's [end] (the abort is A's) or after it (nothing is
 * written). Nothing under the lock sleeps, does I/O or crosses a binder.
 */
class NativeHandover(@Volatile var native: NativeAbort) {
    private val lock = Any()

    @Volatile
    var holder: RunToken? = null
        private set

    fun begin(token: RunToken) = synchronized(lock) {
        holder = token
        native.reset()
        if (token.isInterrupted) native.request()
    }

    fun end(token: RunToken) = synchronized(lock) {
        if (holder === token) holder = null
    }

    internal fun mirror(token: RunToken) = synchronized(lock) {
        if (holder === token) native.request()
    }

    /** Whether the native flag is set now, read under the same lock. */
    fun abortWasSet(): Boolean = synchronized(lock) { native.wasSet() }
}

/** The live runs, and the only ways to interrupt them (G10 §2.0). */
object EngineRuns {

    private object WhisperAbort : NativeAbort {
        override fun reset() = WhisperNative.resetAbort()
        override fun request() = WhisperNative.requestAbort()
        override fun wasSet(): Boolean = WhisperNative.abortWasSet()
    }

    private object LlamaAbort : NativeAbort {
        override fun reset() = com.baba.callvault.summary.LlamaNative.resetAbort()
        override fun request() = com.baba.callvault.summary.LlamaNative.requestAbort()
        // llama has no "unasked abort" check: generate returns text, not a code (§2.0 mirrors only the reset).
        override fun wasSet(): Boolean = false
    }

    /** whisper.cpp's holder: the one on-device transcription or clip token inside the permit. */
    val whisper = NativeHandover(WhisperAbort)

    /** llama.cpp's holder: the one summary token inside the permit. */
    val llama = NativeHandover(LlamaAbort)

    private val live = java.util.concurrent.CopyOnWriteArraySet<RunToken>()

    fun register(token: RunToken) { live += token }

    fun unregister(token: RunToken) { live -= token }

    /** One immutable snapshot of the live tokens, waiting or decoding. */
    fun snapshot(): List<RunToken> = live.toList()

    /** Every live token whose name is in [names] AND whose kind is in [kinds] (r2 M3). Returns how many took [x]. */
    fun interruptFor(names: Collection<String>, kinds: Set<RunKind>, x: Interrupt): Int =
        live.filter { it.name in names && it.kind in kinds }.count { it.interrupt(x) }

    /** The tokens of one WorkManager request: its own watch loop's system stop. */
    fun interruptWork(workId: UUID, x: Interrupt): Int =
        live.filter { it.workId == workId }.count { it.interrupt(x) }

    /** Every live token of [kinds]: today's whole-queue Stop, which G10-B narrows per recording. */
    fun interruptKinds(kinds: Set<RunKind>, x: Interrupt): Int =
        live.filter { it.kind in kinds }.count { it.interrupt(x) }

    /**
     * Every TAP / AFTER_CALL / SWEEP token that the gate tracks as decoding, at any stage (r2 M2). The pill's Stop
     * (G10-B) is its only caller. A worker still in its prelude holds no gate slot and is not reached.
     */
    fun interruptDecoding(x: Interrupt): Int {
        val decoding = TranscriptionRunGate.decodingWorkIds()
        return live.filter { it.kind in RunKind.TRANSCRIPTION && it.workId != null && it.workId in decoding }
            .count { it.interrupt(x) }
    }

    /** Test seam. */
    fun clearForTest() { live.clear() }
}
