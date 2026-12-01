/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Process
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Switches the ring listener ([VoipRingListenerService]) on while app-call recording is on, through
 * the recorder host's shell (`cmd notification allow_listener`), which both modes have: no screen to
 * visit, no new setting. Writing the `enabled_notification_listeners` secure setting from the app was
 * tried first and does nothing on Android 14: the setting changed and the system never bound the
 * listener (measured on the OP9, 2026-11-17).
 *
 * Only a switch we set is ever undone: it is removed again only when we approved it and app-call
 * recording is off; a listener the user enabled themselves is not touched, and not claimed as ours.
 * Every change is read back from the system rather than believed from the host's answer.
 *
 * Runs wherever "Record app calls" changes ([requestSync]): the toggle (Settings and the wizard), a mode
 * switch, a settings import, and once at start after the capability reconcile (review C19). It used to
 * run only at start, so turning app calls off left every app's notifications reaching the listener until
 * the process next started.
 */
object VoipRingListenerAccess {
    private const val TAG = "CV:RingAccess"
    private const val PREFS = "voip_ring_listener"
    private const val KEY_APPROVED_BY_US = "approved_by_us"
    private const val KEY_LAST_LINE = "last_line"
    private const val KEY_USER_OFF = "user_off"

    /** The host may not be connected yet when the app starts: wait for it, but not forever. */
    private const val WAIT_STEP_MS = 5_000L
    private const val WAIT_MAX_MS = 3 * 60_000L

    /** One at a time, off the main thread: the host wait can last minutes. */
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cv-ring-listener-access").apply { isDaemon = true }
    }

    /** Set by the first [requestSync]; every sync reads the preference fresh, so one context serves all. */
    @Volatile
    private var appContext: Context? = null

    private val syncer = CoalescingSyncer(worker) { superseded ->
        appContext?.let { sync(it, superseded) }
    }

    /** What one sync did, for the log and the tests. */
    enum class Outcome { NOTHING_TO_DO, GRANTED_BY_USER, APPROVED, REMOVED, NO_HOST, FAILED, SUPERSEDED, LEFT_OFF }

    /**
     * At most one sync waiting to run, and a newer request supersedes one that is waiting for the host
     * (review of C19): a toggle storm while the host is down used to queue one wait of up to 3 minutes
     * per toggle. Every sync reads the switch when it runs, so the one left standing does what the
     * newest request wanted.
     */
    internal class CoalescingSyncer(
        private val executor: Executor,
        /** Runs one sync; its argument says whether a newer request has come in since it started. */
        private val run: (superseded: () -> Boolean) -> Outcome?,
    ) {
        private val generation = AtomicLong()
        private val queued = AtomicBoolean(false)

        /** The last sync could not reach the host (none connected, or it died mid-call): retry on the next one. */
        private val incomplete = AtomicBoolean(false)

        fun request() {
            generation.incrementAndGet()
            if (!queued.compareAndSet(false, true)) return  // the queued one will read the latest state
            runCatching {
                executor.execute {
                    queued.set(false)
                    val mine = generation.get()
                    val outcome = runCatching { run { generation.get() != mine } }
                        .onFailure { AppLogger.w(TAG, "Ring listener sync failed: ${it.javaClass.simpleName}: ${it.message}") }
                        .getOrNull()
                    when (outcome) {
                        null, Outcome.NO_HOST -> incomplete.set(true)
                        Outcome.SUPERSEDED -> Unit  // the newer request decides
                        else -> incomplete.set(false)
                    }
                }
            }.onFailure {
                queued.set(false)
                AppLogger.w(TAG, "Ring listener sync not queued: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        /**
         * A recorder binder arrived. Queues one retry when the last sync did not reach the host, and
         * nothing otherwise; the flag is cleared here, so a host that keeps reconnecting cannot loop it.
         */
        fun onHostConnected() {
            if (!incomplete.getAndSet(false)) return
            AppLogger.i(TAG, "Recorder host connected: retrying the ring listener sync that could not reach it")
            request()
        }
    }

    /** What a sync decided, as one always-on line. */
    enum class RingLine(internal val template: com.baba.callvault.utils.safelog.templates.VoipLines) {
        APPROVED(com.baba.callvault.utils.safelog.templates.VoipLines.RING_APPROVED),
        REMOVED(com.baba.callvault.utils.safelog.templates.VoipLines.RING_REMOVED),
        FAILED_STILL_APPROVED(com.baba.callvault.utils.safelog.templates.VoipLines.RING_FAILED_STILL_APPROVED),
        FAILED_STILL_NOT_APPROVED(com.baba.callvault.utils.safelog.templates.VoipLines.RING_FAILED_STILL_NOT_APPROVED),
        APPROVED_BY_USER(com.baba.callvault.utils.safelog.templates.VoipLines.RING_APPROVED_BY_USER),
        LEFT_OFF(com.baba.callvault.utils.safelog.templates.VoipLines.RING_LEFT_OFF),
    }

    /** Writes [line] to the always-on log when it differs from the last one written (kept in the access prefs). */
    internal fun recordLine(context: Context, line: RingLine) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_LAST_LINE, null) == line.name) return
        prefs.edit().putString(KEY_LAST_LINE, line.name).apply()
        runCatching { com.baba.callvault.integrations.adb.TransportTimeline.event(context, SafeLine.of(line.template)) }
    }

    /** The phone and the host, behind a seam so the rules can be tested without either. */
    internal interface Port {
        fun wanted(): Boolean
        var approvedByUs: Boolean


        /** The user took our approval away (W3-G08 §5.3, N2-076): the listener is left off until they allow it again. */
        var userOff: Boolean

        /** Ours-and-gone is the user's doing: `approved_by_us = false` and `user_off = true` in ONE commit. Throws when the commit fails. */
        fun markLeftOff()

        /** The system's grant; throws when it cannot be read, so an unreadable system never reads as the user's "off". */
        fun isGranted(): Boolean
        /**
         * Blocks until the recorder host is connected; true when it is. Gives up after the limit, or as
         * soon as [keepWaiting] says the wait no longer serves anything.
         */
        fun awaitHost(keepWaiting: () -> Boolean): Boolean
        /** The host's answer, for the log; null when the host went away. */
        fun setAccess(allow: Boolean): String?
        /** Says what this sync decided (always-on, once per change). Nothing by default. */
        fun noteOutcome(line: RingLine) {}
    }

    /** The row's rule: app calls are on, the user turned the listener off, and the system agrees it is off. */
    internal fun leftOffRowShows(wanted: Boolean, userOff: Boolean, granted: Boolean): Boolean = wanted && userOff && !granted

    /** Whether Settings shows "allow it again". Off the main thread (preferences and the system are read); an unreadable system shows nothing. */
    fun isLeftOff(context: Context): Boolean = try {
        val port = RealPort(context)
        leftOffRowShows(port.wanted(), port.userOff, port.isGranted())
    } catch (e: RuntimeException) {
        false
    }

    /** The row's tap: clears the user's "off" and runs one sync, which approves it again. Off the main thread (it commits). False = not saved, the row stays. */
    fun allowAgain(context: Context): Boolean {
        val saved = try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_USER_OFF, false).commit()
        } catch (e: RuntimeException) {
            false
        }
        if (saved) requestSync(context) else AppLogger.w(TAG, "Ring listener: the allow-again answer could not be saved; the row stays")
        return saved
    }

    /** Queues a [sync] off the main thread. Safe to call from anywhere, any number of times. */
    fun requestSync(context: Context) {
        appContext = context.applicationContext
        syncer.request()
    }

    /**
     * A fresh recorder binder arrived ([RecorderConnection.onDaemonReady]): retry a sync that found no
     * host or lost it mid-call, so the listener does not stay wrong until the next process start.
     * Does not block.
     */
    fun onHostConnected() = syncer.onHostConnected()

    /** [requestSync] when a mode reconcile turned app-call recording on or off. */
    fun syncIfAffected(context: Context, changed: Collection<ModeCapability>) {
        if (ModeCapability.VOIP_RECORDING in changed) requestSync(context)
    }

    /** Brings the system's approval in line with whether app-call recording is on. Blocking: call it off the main thread. */
    fun sync(context: Context, superseded: () -> Boolean = { false }): Outcome? =
        runCatching { syncWith(RealPort(context), superseded) }
            .onFailure { AppLogger.w(TAG, "Ring listener switch failed: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()

    /**
     * The target the system should reach, or null when there is nothing for us to do (the table of W3-G08 §5.3). A grant of ours that is gone
     * while app calls stay on is the user's doing: it is left off ([idle]), never re-approved behind their back.
     */
    private fun target(port: Port): Boolean? {
        if (!port.wanted()) return if (port.approvedByUs) false else null
        val granted = port.isGranted()
        return when {
            granted -> null  // the user's own approval stays theirs; one of ours that still holds needs nothing
            port.approvedByUs || port.userOff -> null  // gone: left off
            else -> true  // first time
        }
    }

    internal fun syncWith(port: Port, superseded: () -> Boolean = { false }): Outcome {
        if (target(port) == null) return idle(port)
        // Re-checked between wait steps, so a stale sync gives up instead of holding the queue for minutes.
        if (!port.awaitHost { !superseded() && target(port) != null }) {
            if (superseded()) {
                AppLogger.d(TAG, "Ring listener sync superseded by a newer request")
                return Outcome.SUPERSEDED
            }
            if (target(port) == null) return idle(port)
            AppLogger.i(TAG, "Ring listener not switched: the recorder host did not connect")
            return Outcome.NO_HOST
        }
        // Read again: the switch may have changed while we waited, and that change queued its own sync.
        val allow = target(port) ?: return idle(port)
        val answer = port.setAccess(allow)
        val nowGranted = port.isGranted()
        if (nowGranted != allow) {
            AppLogger.w(
                TAG,
                "Ring listener ${if (allow) "approval" else "removal"} did not take: the system still " +
                    "reports it ${if (nowGranted) "approved" else "not approved"}; host answered: $answer"
            )
            port.noteOutcome(if (nowGranted) RingLine.FAILED_STILL_APPROVED else RingLine.FAILED_STILL_NOT_APPROVED)
            return Outcome.FAILED
        }
        port.approvedByUs = allow
        if (!allow) port.userOff = false
        port.noteOutcome(if (allow) RingLine.APPROVED else RingLine.REMOVED)
        AppLogger.i(TAG, "Ring listener ${if (allow) "approved" else "removed"} through the host: $answer")
        return if (allow) Outcome.APPROVED else Outcome.REMOVED
    }

    private fun idle(port: Port): Outcome {
        if (!port.wanted()) return Outcome.NOTHING_TO_DO
        val granted = port.isGranted()
        val ours = port.approvedByUs
        val off = port.userOff
        return when {
            granted && !ours -> {
                if (off) port.userOff = false  // the user allowed it again themselves
                port.noteOutcome(RingLine.APPROVED_BY_USER)
                AppLogger.i(TAG, "Ring listener already approved by the user; left as it is")
                Outcome.GRANTED_BY_USER
            }
            granted -> Outcome.NOTHING_TO_DO
            ours && !off -> {
                // Ours, and gone while app calls stayed on: the user turned it off in system settings.
                port.markLeftOff()
                port.noteOutcome(RingLine.LEFT_OFF)
                AppLogger.i(TAG, "Ring listener we approved was turned off by the user; left off, not re-approved")
                Outcome.LEFT_OFF
            }
            off -> {
                port.noteOutcome(RingLine.LEFT_OFF)  // once per change: recordLine skips a repeat
                Outcome.LEFT_OFF
            }
            else -> Outcome.NOTHING_TO_DO
        }
    }

    internal class RealPort(private val context: Context) : Port {
        private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        private val component = ComponentName(context, VoipRingListenerService::class.java)
        private val userId = Process.myUserHandle().hashCode()

        override fun wanted() = AppPreferences(context).isVoipRecordingEnabled()

        override var approvedByUs: Boolean
            get() = prefs.getBoolean(KEY_APPROVED_BY_US, false)
            set(value) { prefs.edit().putBoolean(KEY_APPROVED_BY_US, value).apply() }

        override var userOff: Boolean
            get() = prefs.getBoolean(KEY_USER_OFF, false)
            set(value) { prefs.edit().putBoolean(KEY_USER_OFF, value).apply() }

        override fun markLeftOff() {
            check(prefs.edit().putBoolean(KEY_APPROVED_BY_US, false).putBoolean(KEY_USER_OFF, true).commit()) { "left-off commit failed" }
        }

        override fun isGranted(): Boolean =
            checkNotNull(context.getSystemService(NotificationManager::class.java)) { "no notification service" }
                .isNotificationListenerAccessGranted(component)

        override fun awaitHost(keepWaiting: () -> Boolean): Boolean {
            var waited = 0L
            while (RecorderConnection.service == null && waited < WAIT_MAX_MS) {
                if (!keepWaiting()) return false
                Thread.sleep(WAIT_STEP_MS)
                waited += WAIT_STEP_MS
            }
            val connected = RecorderConnection.service != null
            if (!connected) AppLogger.i(TAG, "Recorder host not connected after ${waited / 1000}s")
            return connected
        }

        override fun setAccess(allow: Boolean): String? =
            RecorderConnection.service?.notificationListenerAccess(component.flattenToString(), allow, userId)

        override fun noteOutcome(line: RingLine) = recordLine(context, line)
    }
}
