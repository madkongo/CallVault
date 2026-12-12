/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.FirstUnlock
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

/**
 * BabApps #554 (c) C3: one loud notice per recorder outage. The first event of an outage (the R1 three-minute alert, a SEEN
 * app-call miss, or a possible one) alerts; every later one updates what is already up, quietly. Persisted (its own small file,
 * commit()) so a new process in the same outage keeps folding instead of alerting again.
 *
 * An outage is "alerted" only once its notice was really shown ([markAlerted], sf H1): a notice that could not be shown leaves
 * the next event to alert. An outage ends at a live tick or a fresh recorder binder ([onLive]); one opened in another boot or
 * more than [MAX_AGE_MS] ago is no outage now (M-8), so a missed end can never fold the next outage's first event into silence.
 */
class OutageNoticeLedger(
    private val store: Store,
    private val wallNow: () -> Long,
    private val boot: () -> Int,
    private val log: (SafeLine) -> Unit,
) {

    interface Store {
        fun load(): State?

        /** False when the write did not land (the caller says so; the next event or tick writes again). */
        fun save(state: State?): Boolean
    }

    data class State(
        val outageStartMs: Long,
        val boot: Int,
        val alerted: Boolean,
        val seen: Int,
        val possible: Int,
        val lastSeenAtMs: Long?,
    )

    enum class Kind(override val logKey: String) : LogKeyed { R1("r1"), SEEN("seen"), POSSIBLE("possible") }

    enum class Act(override val logKey: String) : LogKeyed { ALERT("posted"), FOLD("folded") }

    enum class Trouble(override val logKey: String) : LogKeyed {
        UNREADABLE("unreadable"), // every event then alerts
        WRITE_FAILED("write-failed"), // written again at the next event or tick
        STALE_DROPPED("stale-dropped"), // an outage of another boot, or older than a day, ended
    }

    /** The outage now, or null; a stale one is dropped (and said) on the way. */
    private fun live(): State? {
        val s = store.load() ?: return null
        val age = wallNow() - s.outageStartMs
        if (s.boot == boot() && age in 0 until MAX_AGE_MS) return s
        log(SafeLine.of(TrustLines.OUTAGE_LEDGER, Arg.code(Trouble.STALE_DROPPED)))
        save(null)
        return null
    }

    private fun save(state: State?) {
        if (!store.save(state)) log(SafeLine.of(TrustLines.OUTAGE_LEDGER, Arg.code(Trouble.WRITE_FAILED)))
    }

    private fun fresh() = State(wallNow(), boot(), alerted = false, seen = 0, possible = 0, lastSeenAtMs = null)

    /** The recorder went down (the R1 runner's first down tick). Keeps an outage already open. */
    @Synchronized
    fun outageStarted() {
        if (live() == null) save(fresh())
    }

    /**
     * One event: counted, and the act it gets: ALERT while the outage's notice has not been shown, FOLD after. Opens an outage when
     * none is (a miss before the first tick). Never marks it alerted: [markAlerted] does, after the post.
     */
    @Synchronized
    fun record(kind: Kind): Pair<Act, State> {
        val before = live() ?: fresh()
        val after = before.copy(
            seen = before.seen + if (kind == Kind.SEEN) 1 else 0,
            possible = before.possible + if (kind == Kind.POSSIBLE) 1 else 0,
            lastSeenAtMs = if (kind == Kind.SEEN) wallNow() else before.lastSeenAtMs,
        )
        save(after)
        return (if (before.alerted) Act.FOLD else Act.ALERT) to after
    }

    /** The outage's notice was shown: later events fold. */
    @Synchronized
    fun markAlerted() {
        val s = live() ?: fresh()
        if (!s.alerted) save(s.copy(alerted = true))
    }

    @Synchronized
    fun isAlerted(): Boolean = live()?.alerted == true

    /** A live tick or a fresh recorder binder: the outage is over; the next one alerts again. */
    @Synchronized
    fun onLive() {
        if (store.load() != null) save(null)
    }

    /** The phone's store: a private file, written with commit() (each event is rare). */
    class PrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

        override fun load(): State? {
            val start = prefs.getLong(K_START, -1L).takeIf { it >= 0 } ?: return null
            return State(
                start, prefs.getInt(K_BOOT, Int.MIN_VALUE), prefs.getBoolean(K_ALERTED, false), prefs.getInt(K_SEEN, 0),
                prefs.getInt(K_POSSIBLE, 0), prefs.getLong(K_LAST, -1L).takeIf { it >= 0 },
            )
        }

        override fun save(state: State?): Boolean {
            val e = prefs.edit().clear()
            if (state != null) {
                e.putLong(K_START, state.outageStartMs).putInt(K_BOOT, state.boot).putBoolean(K_ALERTED, state.alerted)
                    .putInt(K_SEEN, state.seen).putInt(K_POSSIBLE, state.possible)
                state.lastSeenAtMs?.let { e.putLong(K_LAST, it) }
            }
            return e.commit()
        }

        private companion object {
            const val FILE = "cv_outage_notice"
            const val K_START = "outage_start_wall_ms"
            const val K_BOOT = "boot"
            const val K_ALERTED = "alerted"
            const val K_SEEN = "seen"
            const val K_POSSIBLE = "possible"
            const val K_LAST = "last_seen_wall_ms"
        }
    }

    companion object {
        /** An outage opened longer ago than this is not the one going on now (M-8). */
        const val MAX_AGE_MS = 24L * 60 * 60 * 1000

        @Volatile private var shared: OutageNoticeLedger? = null

        fun of(context: Context): OutageNoticeLedger = shared ?: synchronized(this) {
            shared ?: run {
                val app = context.applicationContext
                OutageNoticeLedger(
                    PrefsStore(app), { System.currentTimeMillis() }, { FirstUnlock.bootCount(app) },
                    { line -> runCatching { CallEndLog.record(app, line) } },
                ).also { shared = it }
            }
        }

        /** The ledger, or null with one always-on line (sf M3): a ledger that cannot be opened means every event alerts. */
        fun orNull(context: Context): OutageNoticeLedger? = runCatching { of(context) }.getOrElse {
            runCatching { CallEndLog.record(context, SafeLine.of(TrustLines.OUTAGE_LEDGER, Arg.code(Trouble.UNREADABLE))) }
            null
        }

        internal fun forgetForTest() { shared = null }
    }
}
