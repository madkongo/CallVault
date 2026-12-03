/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The recorder's whole takeover state (G02-D2, design W5-G02-D2 r3.1 §3.3). Every field is atomic and no monitor is held
 * across a blocking call, so nothing here can make a stop wait.
 *
 * - [handoffOpen]: a carrier handoff is delivered and not stopped. CAS to false by every stop path.
 * - [handoffGen] (R5-M1): grows at the first delivery of a call and at every stop; a takeover remembers the generation it
 *   started in and installs only into that one, so an open that finishes after its call ended can never reach the next call.
 * - [sessions]: the audio session id of every record this handoff opened (a re-arm included). Only the first delivery of a
 *   call or a stop empties it (M7); a re-arm only adds. A stale id only makes the release proof stricter.
 * - [takenOverToken]: the app's call token of the takeover attempted for this call (R5-M2). 0 = none.
 * - [takeoverBusy] (M5, L4): set from the precondition CAS and cleared only by the takeover's own `finally`, after it disposed
 *   what it opened (or once a TAKEN one's slot is emptied). A stop never clears it.
 */
internal class TakeoverState(private val nowMs: () -> Long = android.os.SystemClock::elapsedRealtime) {
    val handoffOpen = AtomicBoolean(false)
    val handoffGen = AtomicLong(0L)
    val takenOverToken = AtomicLong(0L)
    val takeoverBusy = AtomicBoolean(false)
    private val sessionIds = CopyOnWriteArraySet<Int>()

    /** When the FIRST delivery of the current call, and of the one before it, happened (the boot clock, shared with the app); 0 = none yet. */
    private val currentDeliveryMs = AtomicLong(0L)
    private val previousDeliveryMs = AtomicLong(0L)

    /**
     * True when [token] was made before the PREVIOUS call's first delivery, so it belongs to an earlier call whose ask sat in the binder queue (r2
     * Kotlin M3). A token carries its creation time ([TakeoverTokenTime]); a call's hooks are built before its own delivery and after the delivery
     * of every earlier call, so the current call's token is always newer than [previousDeliveryMs] and an earlier call's never is.
     */
    fun isStaleToken(token: Long): Boolean = previousDeliveryMs.get().let { prev -> prev > 0L && TakeoverTokenTime.createdAtMs(token) <= prev }

    /** What the proof reads: a copy taken now (L2), so a stop that empties the set cannot change a pass in flight. */
    fun sessionsSnapshot(): Set<Int> = sessionIds.toSet()

    fun noteSession(id: Int) {
        // 0 and below are not real session ids (AUDIO_SESSION_ID_GENERATE is 0, and policy rows for system clients read 0): never looked for.
        if (id > 0) sessionIds.add(id)
    }

    /**
     * A `startHandoff` arrived. The first delivery of a call (nothing was open) starts a new generation and forgets the last
     * call's token and ids; a re-arm only adds. Called under the recorder's capture gate, so a takeover's precondition (taken
     * under the same gate) sees either all of this or none. Returns true for the first delivery.
     */
    fun onDelivery(): Boolean {
        if (!handoffOpen.compareAndSet(false, true)) return false
        handoffGen.incrementAndGet()
        sessionIds.clear()
        takenOverToken.set(0L)
        previousDeliveryMs.set(currentDeliveryMs.get())
        currentDeliveryMs.set(nowMs())
        return true
    }

    /**
     * Every stop path (stopHandoff, the stray release, destroy). Never waits and never touches [takeoverBusy] (L4). Returns
     * true when this call was the one that closed it.
     */
    fun onStop(): Boolean {
        val wasOpen = handoffOpen.compareAndSet(true, false)
        handoffGen.incrementAndGet()
        sessionIds.clear()
        takenOverToken.set(0L)
        return wasOpen
    }

    /** True while a start of any other capture must be refused (M5). */
    fun isBusy(): Boolean = takeoverBusy.get()
}

/** The call token's time part: the app's boot-clock milliseconds when the call's hooks were built, above 20 bits of per-process counter (see `TakeoverToken`). */
internal object TakeoverTokenTime {
    const val COUNTER_BITS = 20
    fun createdAtMs(token: Long): Long = token ushr COUNTER_BITS
}
