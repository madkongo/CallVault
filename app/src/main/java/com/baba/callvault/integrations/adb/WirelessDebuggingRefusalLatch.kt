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
class WirelessDebuggingRefusalLatch(
    private val store: RefusalLatchStore? = null,
    private val bootCount: () -> Int = { -1 },
    /** The link's signature now (see [RefusalLatchStore.linkSignatureOf]). */
    private val linkSignature: () -> String = { "" },
) {
    private var latched = false
    private var identity: String? = null
    private var generation = 0L

    /** Set by a restore: the refusal stands for the network with this hash, but the link generation of the dead process means nothing now. */
    private var restoredHash: String? = null
    private var restoredPending = false
    private var restoredSignature = ""

    init {
        val saved = store?.load()
        val boot = bootCount()
        // A refusal belongs to one boot: after a reboot every network is looked at again. A phone with no boot_count (-1) keeps none.
        if (saved != null && boot >= 0 && saved.boot == boot) {
            latched = true
            restoredHash = saved.identityHash
            restoredSignature = saved.linkSignature
            restoredPending = true
        } else if (saved != null) {
            store?.clear()
        }
    }

    @get:Synchronized
    val isLatched: Boolean get() = latched

    @Synchronized
    fun onRefused(identity: String?, linkGeneration: Long) {
        latched = true
        this.identity = identity
        this.generation = linkGeneration
        restoredPending = false
        restoredHash = null
        store?.save(RefusalLatchStore.hashOf(identity), linkGeneration, bootCount(), linkSignature())
    }

    /** True while the refusal still stands on the network it was seen on. */
    @Synchronized
    fun blocks(identity: String?, linkGeneration: Long): Boolean {
        if (!latched) return false
        if (restoredPending) {
            // First look after a process death: the same network keeps the refusal, and from here its link generation counts as before.
            // Another network, or the same one whose link changed while the process was dead (a new IP, a roam): the refusal does not carry over.
            if (RefusalLatchStore.hashOf(identity) != restoredHash || linkSignature() != restoredSignature) {
                clearLocked()
                return false
            }
            this.identity = identity
            this.generation = linkGeneration
            restoredPending = false
            restoredHash = null
            store?.save(RefusalLatchStore.hashOf(identity), linkGeneration, bootCount(), linkSignature())
            return true
        }
        return this.identity == identity && this.generation == linkGeneration
    }

    companion object {
        @Volatile private var instance: WirelessDebuggingRefusalLatch? = null
        @Volatile private var appContext: android.content.Context? = null

        /** The thread that last made the shared latch: a test checks the first creation never runs on the main looper. */
        @Volatile internal var lastCreatedOnThreadForTest: String? = null

        /**
         * One per process, so the connect paths (a user's button, an approval) can end it without going through the service. Made by its first user, not by
         * Application.onCreate: the creation reads storage, so on the main looper it runs on a worker ([OffMainInit]).
         */
        val shared: WirelessDebuggingRefusalLatch
            get() = instance ?: synchronized(this) {
                instance ?: OffMainInit.run(BoundedName.WD_LATCH_INIT, 3_000L) { build() }.also { instance = it }
            }

        private fun build(): WirelessDebuggingRefusalLatch {
            lastCreatedOnThreadForTest = Thread.currentThread().name
            val app = appContext ?: return WirelessDebuggingRefusalLatch()
            return WirelessDebuggingRefusalLatch(
                RefusalLatchStore(app),
                { runCatching { android.provider.Settings.Global.getInt(app.contentResolver, "boot_count", -1) }.getOrDefault(-1) },
                { RefusalLatchStore.linkSignatureOf(app) },
            )
        }

        /** Application.onCreate (and a test's new "process"): remembers the app so the shared latch is backed by the durable store, without reading it here (N2-129). */
        fun attach(context: android.content.Context) {
            appContext = context.applicationContext
            instance = null
            lastCreatedOnThreadForTest = null
        }

        /** Tests only: null until the shared latch is first made after an [attach]. */
        internal fun lastCreatedOnThreadForTestAfterAttach(): String? = lastCreatedOnThreadForTest
    }

    /** Forgets the refusal; returns whether there was one. */
    @Synchronized
    fun clear(): Boolean = clearLocked()

    private fun clearLocked(): Boolean {
        val was = latched
        latched = false
        identity = null
        restoredPending = false
        restoredHash = null
        store?.clear()
        return was
    }
}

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
