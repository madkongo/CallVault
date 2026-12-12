/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

/**
 * Who may run now, across every [TranscriptionWorker] in this process (review C124).
 *
 * An after-call run is its own unique work, so it no longer queues behind (or in front of) a tapped
 * run in one WorkManager chain; this gate is what keeps the unattended run from decoding on top of
 * another run instead. A worker that is refused returns retry and is asked again later.
 *
 * - [Kind.AFTER_CALL]: enters only when nothing else is running.
 * - [Kind.TAP]: enters unless an after-call run is running (a tap never waits for a sweep: it did not before).
 * - [Kind.SWEEP]: always enters, as before.
 */
internal object TranscriptionRunGate {

    enum class Kind { AFTER_CALL, TAP, SWEEP }

    private val lock = Any()
    private var active = 0
    private var afterCallActive = false

    /** The work ids of the runs inside the gate: the "decoding run" the pill's Stop reaches (G10 §2.0, r2 M2). */
    private val decoding = mutableSetOf<java.util.UUID>()

    /** True when [kind] may run now; the caller must then call [leave] exactly once. */
    fun tryEnter(kind: Kind, workId: java.util.UUID? = null): Boolean = synchronized(lock) {
        val allowed = when (kind) {
            Kind.AFTER_CALL -> active == 0
            Kind.TAP -> !afterCallActive
            Kind.SWEEP -> true
        }
        if (allowed) {
            active++
            if (kind == Kind.AFTER_CALL) afterCallActive = true
            if (workId != null) decoding += workId
        }
        allowed
    }

    /**
     * [didRealWork]: the run transcribed something. Only then do the leave hooks run (BabApps #576): a run that left because it
     * could not start (no model, nothing to do, a failure) freed nothing a waiting run needs, and a kick from it only woke the
     * waiting runs into the same failure, over and over.
     */
    fun leave(kind: Kind, workId: java.util.UUID? = null, didRealWork: Boolean = true) {
        synchronized(lock) {
            if (active > 0) active--
            if (kind == Kind.AFTER_CALL) afterCallActive = false
            if (workId != null) decoding -= workId
        }
        if (!didRealWork) return
        // Outside the lock: a refused run may enter now, so it is kicked instead of waiting out its back-off (G10 §3.9).
        leaveHooks.forEach { hook ->
            runCatching { hook(workId) }.onFailure { com.baba.callvault.utils.AppLogger.w("CV:TranscriptionRunGate", "A leave hook failed: ${it.javaClass.simpleName}") }
        }
    }

    private val leaveHooks = java.util.concurrent.CopyOnWriteArrayList<(java.util.UUID?) -> Unit>()

    /**
     * Called after every [leave] with the leaving run's work id, on its thread; must not block. [TranscriptionKick] wires
     * itself here, and never rebuilds the run that left (r2 H1).
     */
    fun addLeaveHook(hook: (java.util.UUID?) -> Unit) { leaveHooks += hook }

    fun removeLeaveHook(hook: (java.util.UUID?) -> Unit) { leaveHooks -= hook }

    /** One snapshot of the work ids inside the gate. */
    fun decodingWorkIds(): Set<java.util.UUID> = synchronized(lock) { decoding.toSet() }

    /** Whether this is the only run in the process, i.e. the one that owns the engine (review C179). */
    fun isOnlyRun(): Boolean = synchronized(lock) { active <= 1 }

    /** Test seam. */
    fun reset() = synchronized(lock) { active = 0; afterCallActive = false; decoding.clear() }
}
