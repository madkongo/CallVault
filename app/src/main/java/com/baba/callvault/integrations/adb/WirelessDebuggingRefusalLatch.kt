/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * "Android refuses Wireless debugging on this network" (BaseConnect.WIRELESS_DEBUGGING_REFUSED), remembered so the
 * keep-alive stops trying until something that can change the answer happens (audit #14, review C130).
 *
 * Before this the keep-alive wrote the switch on, watched Android write it off again, and did the same a minute later,
 * for as long as the phone stayed on that network. The refusal is terminal until the network changes (a new network, a new
 * access point or a new IP: [identity] or [linkGeneration] differs) or the user acts (they switch Wireless debugging on, or
 * press something that asks for it: [clear]). Thread-safe.
 */
class WirelessDebuggingRefusalLatch {
    private var latched = false
    private var identity: String? = null
    private var generation = 0L

    @get:Synchronized
    val isLatched: Boolean get() = latched

    @Synchronized
    fun onRefused(identity: String?, linkGeneration: Long) {
        latched = true
        this.identity = identity
        this.generation = linkGeneration
    }

    /** True while the refusal still stands on the network it was seen on. */
    @Synchronized
    fun blocks(identity: String?, linkGeneration: Long): Boolean =
        latched && this.identity == identity && this.generation == linkGeneration

    companion object {
        /** One per process, so the connect paths (a user's button, an approval) can end it without going through the service. */
        val shared = WirelessDebuggingRefusalLatch()
    }

    /** Forgets the refusal; returns whether there was one. */
    @Synchronized
    fun clear(): Boolean {
        val was = latched
        latched = false
        identity = null
        return was
    }
}

/**
 * What counts as Android refusing Wireless debugging: the setting read back as an explicit 0 after our write. A setting that
 * cannot be read at all (Android 17 hides it from apps, Q04, GitHub #40) reads as null and is NOT a refusal.
 */
object WirelessDebuggingRefusal {
    fun isRefusal(readBackAfterOurWrite: Int?): Boolean = readBackAfterOurWrite == 0
}

/** Collects a refusal seen on THIS thread during one keep-alive attempt, so a refusal from anyone else's connect is never read as ours. */
object RefusalCapture {
    private val current = ThreadLocal<java.util.concurrent.atomic.AtomicBoolean?>()

    fun <T> around(flag: java.util.concurrent.atomic.AtomicBoolean, block: () -> T): T {
        val previous = current.get()
        current.set(flag)
        try {
            return block()
        } finally {
            current.set(previous)
        }
    }

    /** Called where the refusal is detected. */
    fun note() { current.get()?.set(true) }
}

/** Same idea as [RefusalCapture]: "no connect service" seen on THIS launch thread, not another caller on the shared back-off (review R2). */
object NoServiceCapture {
    private val current = ThreadLocal<java.util.concurrent.atomic.AtomicBoolean?>()

    fun <T> around(flag: java.util.concurrent.atomic.AtomicBoolean, block: () -> T): T {
        val previous = current.get()
        current.set(flag)
        try {
            return block()
        } finally {
            current.set(previous)
        }
    }

    fun note() { current.get()?.set(true) }
}
