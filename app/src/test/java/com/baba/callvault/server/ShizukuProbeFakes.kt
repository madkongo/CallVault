/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.DeadObjectException
import android.os.IBinder
import io.mockk.every
import io.mockk.mockk

/** A recorder host the probe can be pointed at: a fresh binder identity each. */
internal fun fakeHost(): IRecorderService {
    val binder = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true; every { pingBinder() } returns true }
    return mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns binder }
}

internal class FakeLedger(var stored: Pair<Int, Int>? = null, var failWrites: Boolean = false) : RetireLedger {
    val events = mutableListOf<String>()
    var throwOnCount = false
    override fun count(boot: Int): Int = if (throwOnCount) throw IllegalStateException("store locked") else stored?.takeIf { it.first == boot }?.second ?: 0
    override fun record(boot: Int): Boolean {
        events += "record"
        if (failWrites) return false
        stored = boot to (count(boot) + 1)
        return true
    }
}

/** What the real environment does, scripted: the answers are set by the test, the effects are counted. */
internal class FakeProbeEnv(
    val ledger: FakeLedger = FakeLedger(),
    var boot: Int = 7,
) : ProbeEnv {
    var now = 1_000_000L
    var callActive = false
    var pings = true
    var trip: ProbeTrip = ProbeTrip.Failed(DeadObjectException())
    var retireResult = ProbeRetire.RETIRED
    var roundTripThrows: Throwable? = null
    /** Time that passes before the stamp (the lock wait and the at-lock round trip), and between the stamp and the end of the retire. */
    var beforeStampMs = 0L
    var afterStampMs = 0L
    val retired = mutableListOf<IRecorderService>()
    var rewarms = 0
    val order = mutableListOf<String>()

    override fun nowMs() = now
    override fun bootCount() = boot
    override fun ledger(): RetireLedger = ledger
    override fun callActive() = callActive
    override fun pings(host: IRecorderService) = pings
    override fun roundTrip(host: IRecorderService): ProbeTrip = roundTripThrows?.let { throw it } ?: trip
    override fun retire(host: IRecorderService, beforeDestroy: () -> Boolean): ProbeRetire {
        if (retireResult != ProbeRetire.RETIRED) return retireResult
        now += beforeStampMs
        if (!beforeDestroy()) return ProbeRetire.REFUSED
        now += afterStampMs
        order += "destroy"
        retired += host
        return ProbeRetire.RETIRED
    }
    var onRewarm: () -> Unit = {}
    override fun rewarm() { rewarms++; order += "rewarm"; onRewarm() }
}
