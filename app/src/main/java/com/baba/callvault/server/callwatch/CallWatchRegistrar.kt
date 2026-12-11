/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import android.content.Context
import android.content.ContextWrapper
import android.os.IBinder
import android.telephony.PhoneStateListener
import android.telephony.PreciseCallState
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Registers the recorder for pushed call states as shell (design 2026-12-10 §5.3, from the 2026-12-10 spike): the hidden
 * `TelephonyRegistryManager` built on a context that answers `com.android.shell`, one legacy [PhoneStateListener] per registration with
 * plain + precise call state. The method shape is picked per SDK band and checked by its exact parameter types; any other shape is
 * `FAILED(shape)`, never a guessed order. Proof = the initial callback within 1 s; a callback received means registered whatever the
 * invoke threw. Numbers never leave this class: a push only says whether one came.
 */
class CallWatchRegistrar(private val sink: (CallPush, Boolean) -> Unit, private val log: CallWatchLog) {

    private class ShellContext : ContextWrapper(null) {
        override fun getPackageName() = SHELL
        override fun getOpPackageName() = SHELL
        override fun getAttributionTag(): String? = null
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
    }

    @Suppress("DEPRECATION")
    private inner class Listener(val reg: String, val subId: Int?) : PhoneStateListener(Executor { it.run() }) {
        val firstCallback = CountDownLatch(1)
        @Volatile private var plainSeen = false
        @Volatile private var preciseSeen = false
        @Volatile private var lastPrecise: Edge? = null

        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            val initial = !plainSeen
            plainSeen = true
            firstCallback.countDown()
            val edge = when (state) { 1 -> Edge.PLAIN_RINGING; 2 -> Edge.PLAIN_OFFHOOK; else -> Edge.PLAIN_IDLE }
            deliver(CallPush(reg, edge, subId, hasNumber = !phoneNumber.isNullOrEmpty()), initial)
        }

        /** Not an override at compile time (the framework method is @SystemApi); ART dispatches to it by name and descriptor. */
        @Suppress("unused")
        fun onPreciseCallStateChanged(state: PreciseCallState) {
            val initial = !preciseSeen
            preciseSeen = true
            firstCallback.countDown()
            val edge = runCatching { preciseEdge(state.ringingCallState, state.foregroundCallState, state.backgroundCallState) }
                .onFailure { log.add("CW_REG precise_unread=${it.javaClass.simpleName} reg=$reg") }.getOrNull() ?: return
            if (!initial && edge == lastPrecise) return
            lastPrecise = edge
            deliver(CallPush(reg, edge, subId), initial)
        }
    }

    private val listeners = mutableListOf<Listener>()
    private val registryLink = DeathLink()
    /** True between a register() and an unregister(): a re-registration after a registry death runs only while it is wanted. */
    @Volatile private var wanted = false
    /** Bumped at every registry death and unregister, so an older retry loop stops. */
    @Volatile private var generation = 0
    private var trm: Any? = null
    private var method: Method? = null
    @Volatile var state: String = "OFF(not_armed)"
        private set
    @Volatile var regsField: String = ""
        private set
    @Volatile var since: Long = 0L
        private set

    private fun deliver(push: CallPush, initial: Boolean) = runCatching { sink(push, initial) }
        .onFailure { log.add("CW_REG sink_threw=${it.javaClass.simpleName}") }

    /** Registers DEFAULT plus one per active subscription (read best-effort). Idempotent: a second call while LIVE does nothing. */
    @Synchronized
    fun register(sdk: Int = android.os.Build.VERSION.SDK_INT): String {
        wanted = true
        if (state == "LIVE") return state
        val m = try {
            val r = trm ?: newTrm().also { trm = it }
            method ?: findShape(r.javaClass, sdk).also { method = it }
        } catch (t: Throwable) {
            log.add("CW_REG FAILED(shape) err=${t.javaClass.simpleName}")
            state = "FAILED(shape)"
            return state
        }
        if (m == null) {
            log.add("CW_REG FAILED(shape) methods=${trm?.javaClass?.declaredMethods?.filter { it.name.startsWith("listen") }?.size ?: 0}")
            state = "FAILED(shape)"
            return state
        }
        val subs = activeSubIds()
        log.add("CW_SUBS n=${subs?.size ?: "unread"}")
        val wanted = listOf(DEFAULT_SUB to CallWatch.DEFAULT_REG) + (subs.orEmpty().map { it to "sub$it" })
        val parts = mutableListOf<String>()
        wanted.forEach { (sub, reg) ->
            val l = listeners.firstOrNull { it.reg == reg } ?: Listener(reg, sub.takeIf { it != DEFAULT_SUB }).also { listeners += it }
            val proof = listen(m, sub, l, EVENTS, sdk)
            parts += "$reg:$proof"
        }
        regsField = parts.joinToString(",")
        state = if (parts.any { it.endsWith(":cb") || it.endsWith(":invoke") }) "LIVE" else "FAILED(no_callback)"
        if (state == "LIVE") since = System.currentTimeMillis()
        log.add("CW_REG ${state} regs=${regsField}")
        linkRegistryDeath()
        return state
    }

    @Synchronized
    fun unregister(why: String) {
        val m = method
        wanted = false
        generation++
        if (m != null) listeners.forEach { l ->
            runCatching { m.invoke(trm, *args(m, l.subId ?: DEFAULT_SUB, l, 0, false, android.os.Build.VERSION.SDK_INT)) }
                .onFailure { log.add("CW_REG unregister_threw=${((it as? java.lang.reflect.InvocationTargetException)?.cause ?: it).javaClass.simpleName} reg=${l.reg}") }
        }
        listeners.clear()
        registryLink.clear()
        state = "OFF(${why.filter { it.isLetterOrDigit() || it == '_' }.take(16)})"
        log.add("CW_REG ${state}")
    }

    /** One invoke; the proof is the initial callback within 1 s (A11 sends none: an invoke that did not throw is `invoke`). */
    private fun listen(m: Method, sub: Int, l: Listener, events: Int, sdk: Int): String {
        var threw: Throwable? = null
        try { m.invoke(trm, *args(m, sub, l, events, true, sdk)) } catch (t: Throwable) { threw = (t as? java.lang.reflect.InvocationTargetException)?.cause ?: t }
        val got = l.firstCallback.await(PROOF_MS, TimeUnit.MILLISECONDS)
        return when {
            got -> "cb"
            threw is IllegalStateException -> "failed_limit"
            threw != null -> "failed"
            sdk <= 30 -> "invoke"
            else -> "failed_no_cb"
        }.also { if (threw != null) log.add("CW_REG invoke_threw=${threw.javaClass.simpleName} proof=$it") }
    }

    private fun args(m: Method, sub: Int, l: Listener, events: Int, notifyNow: Boolean, sdk: Int): Array<Any?> =
        if (sdk >= 33) arrayOf(sub, false, false, SHELL, null, l, events, notifyNow) else arrayOf(sub, SHELL, null, l, events, notifyNow)

    private fun newTrm(): Any {
        val k = android.telephony.TelephonyRegistryManager::class.java.getDeclaredConstructor(Context::class.java)
        k.isAccessible = true
        return k.newInstance(ShellContext())
    }

    private fun linkRegistryDeath() {
        runCatching { registryLink.link(service("telephony.registry"), IBinder.DeathRecipient { onRegistryDied() }) }
            .onFailure { log.add("CW_REG link_failed=${it.javaClass.simpleName}") }
    }

    /** The registry died: every registration is gone. Re-registered with backoff while still wanted (review sf HIGH); one loop at a time. */
    private fun onRegistryDied() {
        log.add("CW_REG_LOST why=registry_died")
        val gen = synchronized(this) {
            state = "BROKEN(registry)"; trm = null; method = null; listeners.clear(); registryLink.clear()
            ++generation
        }
        Thread({
            CallWatchReregister.run(
                attempt = { register() },
                wanted = { wanted && generation == gen },
                sleep = { runCatching { Thread.sleep(it) } },
                log = log,
            )
        }, "cv-callwatch-rereg").apply { isDaemon = true; start() }
    }

    private fun service(name: String): IBinder = com.baba.callvault.server.AppStartBinderSender.systemService(name) ?: error("no $name")

    /** Active subscription ids from `isub`, or null when they cannot be read (DEFAULT still covers the default voice SIM). */
    private fun activeSubIds(): List<Int>? = runCatching {
        val b = service("isub")
        val sub = com.android.internal.telephony.ISub.Stub::class.java.getMethod("asInterface", IBinder::class.java).invoke(null, b)
        val m = sub.javaClass.methods.firstOrNull { it.name == "getActiveSubIdList" }
            ?: return@runCatching null.also { log.add("CW_SUBS unread=no_method") }
        val a = m.parameterTypes.map { t -> if (t == java.lang.Boolean.TYPE) false else null }.toTypedArray()
        (m.invoke(sub, *a) as? IntArray)?.toList()?.filter { it >= 0 && it != DEFAULT_SUB }?.take(MAX_SUBS)
    }.onFailure { log.add("CW_SUBS unread=${((it as? java.lang.reflect.InvocationTargetException)?.cause ?: it).javaClass.simpleName}") }.getOrNull()

    companion object {
        const val SHELL = "com.android.shell"
        /** DEFAULT_SUBSCRIPTION_ID; never -1 (the OP9 rejects it). */
        const val DEFAULT_SUB = Int.MAX_VALUE
        const val EVENTS = 0x20 or 0x800
        private const val PROOF_MS = 1_000L
        private const val MAX_SUBS = 4

        private val INT = Integer.TYPE
        private val BOOL = java.lang.Boolean.TYPE
        private val STR = String::class.java

        /** The exact shape per SDK band (§5.3 table); anything else is null = FAILED(shape). */
        fun findShape(c: Class<*>, sdk: Int): Method? {
            val psl = PhoneStateListener::class.java
            val (name, shape) = when {
                sdk <= 30 -> "listenForSubscriber" to listOf(INT, STR, STR, psl, INT, BOOL)
                sdk <= 32 -> "listenFromListener" to listOf(INT, STR, STR, psl, INT, BOOL)
                else -> "listenFromListener" to listOf(INT, BOOL, BOOL, STR, STR, psl, INT, BOOL)
            }
            return c.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.toList() == shape }?.also { it.isAccessible = true }
        }

        /** PRECISE_CALL_STATE_*: IDLE 0, ACTIVE 1, HOLDING 2, DIALING 3, ALERTING 4, INCOMING 5, WAITING 6, DISCONNECTED 7, DISCONNECTING 8. */
        fun preciseEdge(ringing: Int, foreground: Int, background: Int): Edge = when {
            ringing == 5 || ringing == 6 -> Edge.PRECISE_INCOMING
            foreground == 3 -> Edge.PRECISE_DIALING
            foreground == 4 -> Edge.PRECISE_ALERTING
            foreground == 1 -> Edge.PRECISE_ACTIVE
            background == 2 || foreground == 2 -> Edge.PRECISE_HOLDING
            else -> Edge.PRECISE_IDLE
        }
    }
}
