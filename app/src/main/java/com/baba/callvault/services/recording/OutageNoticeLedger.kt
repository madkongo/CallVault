/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines

/**
 * BabApps #554 (c) C3: one loud notice per recorder outage. The first event of an outage (the R1 three-minute alert, a SEEN
 * app-call miss, or a possible one) alerts; every later one is folded quietly into what is already up. A live tick ends the
 * outage. Persisted (its own small file, commit()) so a new process in the same outage keeps folding instead of alerting again.
 */
class OutageNoticeLedger(private val store: Store) {

    interface Store {
        fun load(): State?
        fun save(state: State?)
    }

    data class State(val outageStartMs: Long, val alerted: Boolean, val seen: Int, val possible: Int, val lastSeenAtMs: Long?)

    enum class Kind(override val logKey: String) : LogKeyed { R1("r1"), SEEN("seen"), POSSIBLE("possible") }

    enum class Act(override val logKey: String) : LogKeyed { ALERT("posted"), FOLD("folded") }

    /** The recorder went down at [atMs] (the R1 runner's first down tick). Keeps an outage already open. */
    @Synchronized
    fun outageStarted(atMs: Long) {
        if (store.load() == null) store.save(State(atMs, alerted = false, seen = 0, possible = 0, lastSeenAtMs = null))
    }

    /** One event at [atMs]: ALERT for the outage's first, FOLD for the rest. Opens an outage when none is (a miss before the first tick). */
    @Synchronized
    fun onEvent(kind: Kind, atMs: Long): Pair<Act, State> {
        val before = store.load() ?: State(atMs, alerted = false, seen = 0, possible = 0, lastSeenAtMs = null)
        val after = before.copy(
            alerted = true,
            seen = before.seen + if (kind == Kind.SEEN) 1 else 0,
            possible = before.possible + if (kind == Kind.POSSIBLE) 1 else 0,
            lastSeenAtMs = if (kind == Kind.SEEN) atMs else before.lastSeenAtMs,
        )
        store.save(after)
        return (if (before.alerted) Act.FOLD else Act.ALERT) to after
    }

    /** A live tick: the outage is over; the next one alerts again. */
    @Synchronized
    fun onLive() {
        if (store.load() != null) store.save(null)
    }

    fun current(): State? = store.load()

    /** The phone's store: a private file, written with commit() (each event is rare). */
    class PrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

        override fun load(): State? {
            val start = prefs.getLong(K_START, -1L).takeIf { it >= 0 } ?: return null
            return State(start, prefs.getBoolean(K_ALERTED, false), prefs.getInt(K_SEEN, 0), prefs.getInt(K_POSSIBLE, 0), prefs.getLong(K_LAST, -1L).takeIf { it >= 0 })
        }

        override fun save(state: State?) {
            val e = prefs.edit().clear()
            if (state != null) {
                e.putLong(K_START, state.outageStartMs).putBoolean(K_ALERTED, state.alerted).putInt(K_SEEN, state.seen).putInt(K_POSSIBLE, state.possible)
                state.lastSeenAtMs?.let { e.putLong(K_LAST, it) }
            }
            e.commit()
        }

        private companion object {
            const val FILE = "cv_outage_notice"
            const val K_START = "start"
            const val K_ALERTED = "alerted"
            const val K_SEEN = "seen"
            const val K_POSSIBLE = "possible"
            const val K_LAST = "last_seen"
        }
    }

    companion object {
        @Volatile private var shared: OutageNoticeLedger? = null

        fun of(context: Context): OutageNoticeLedger =
            shared ?: synchronized(this) { shared ?: OutageNoticeLedger(PrefsStore(context)).also { shared = it } }
    }
}

/** BabApps #554 C3: an app-call miss meets the outage ledger: the first event of an outage alerts, the rest are folded quietly. */
object OutageMissNotice {
    fun miss(context: Context, kind: OutageNoticeLedger.Kind, report: (quiet: Boolean) -> Unit) {
        val (act, state) = runCatching { OutageNoticeLedger.of(context).onEvent(kind, System.currentTimeMillis()) }
            .onFailure { AppLogger.w("CV:OutageLedger", "ledger unreadable, the miss alerts: ${it.javaClass.simpleName}") }
            .getOrElse { OutageNoticeLedger.Act.ALERT to null } // the ledger unreadable: the louder side, never a lost notice
        val line = SafeLine.of(TrustLines.OUTAGE_NOTICE, Arg.code(act), Arg.count(state?.seen ?: 0), Arg.count(state?.possible ?: 0))
        runCatching { CallEndLog.record(context, line) }
        report(act == OutageNoticeLedger.Act.FOLD)
    }
}
