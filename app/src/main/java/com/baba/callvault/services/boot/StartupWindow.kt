/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.boot.StartupWindowPolicy.Held
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.ConcurrentHashMap

/**
 * BabApps #538 (design 2026-12-08-design-boot-notices.md section 4.2): the saved per-boot start-up window. The rules are in
 * [StartupWindowPolicy]; this holds the state, so a process killed mid-start loses nothing: the window is keyed by the boot (the boot count, or the
 * boot's wall clock where the count cannot be read) and dated on `elapsedRealtime`, which survives the process.
 *
 * It opens once per boot ([openWindow]) and never reopens in the same boot. It holds only the KINDS of notice it holds back ([Held]), never text:
 * when it ends, the cause is read fresh and one notice for it is posted ([StartupNotices]). The state is kept in memory too, so a notice site
 * that asks ([gate]) costs a field read, not a file read.
 *
 * A window that cannot be read or saved holds NOTHING (the safe direction: the notice is posted as it was before this change) and says so.
 */
object StartupWindow {
    private const val PREFS = "cv_startup_window"
    private const val KEY_BOOT_COUNT = "boot_count"
    private const val KEY_BOOT_WALL = "boot_wall"
    private const val KEY_OPENED_AT = "opened_at_elapsed"
    private const val KEY_FAILED_RUNS = "failed_runs"
    private const val KEY_HELD = "held"
    private const val KEY_CLOSED = "closed"

    /** Who opens the window, for the log. */
    enum class OpenedBy { BOOT_RECEIVER, APP_START }

    /** The saved window: its boot, when it opened, the failed runs so far, what it holds, and how it ended (null while open). */
    data class Snapshot(
        val bootCount: Int,
        val bootWallMs: Long,
        val openedAtElapsedMs: Long,
        val failedRuns: Int,
        val held: Set<Held>,
        val closed: Close?,
    )

    /** What a notice site is told: [held] to leave the post alone; [closeAfterPost] to close the window once its own post has gone out (a cause start-up cannot fix). */
    data class Gate(val held: Boolean, val closeAfterPost: Close?) {
        companion object {
            val POST = Gate(held = false, closeAfterPost = null)
        }
    }

    private val lock = Any()
    @Volatile private var cache: Snapshot? = null
    @Volatile private var loaded = false
    private val saidOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile internal var elapsedNow: () -> Long = { SystemClock.elapsedRealtime() }
    @Volatile internal var wallNow: () -> Long = { System.currentTimeMillis() }
    @Volatile internal var bootCountOf: (Context) -> Int = { c -> runCatching { Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1) }

    // ---- reading ----

    /** This boot's window, open or closed; null when none was opened (or the saved one is from an earlier boot). */
    fun current(context: Context): Snapshot? {
        val snap = loadedSnapshot(context) ?: return null
        return snap.takeIf { belongsToThisBoot(context, it) }
    }

    /** This boot's window while it is open. */
    fun currentOpen(context: Context): Snapshot? = current(context)?.takeIf { it.closed == null }

    /** Whole seconds since the window opened. */
    fun ageSeconds(snap: Snapshot): Long = (elapsedNow() - snap.openedAtElapsedMs).coerceAtLeast(0L) / 1000

    private fun belongsToThisBoot(context: Context, s: Snapshot): Boolean {
        val count = bootCountOf(context)
        val elapsed = elapsedNow()
        return StartupWindowPolicy.isSameBoot(s.bootCount, s.bootWallMs, s.openedAtElapsedMs, count, wallNow() - elapsed, elapsed)
    }

    private fun loadedSnapshot(context: Context): Snapshot? {
        if (loaded) return cache
        synchronized(lock) {
            if (loaded) return cache
            cache = try {
                read(context)
            } catch (e: Exception) {
                say(context, SafeLine.of(SystemLines.SW_WINDOW_UNREADABLE, Arg.failure(e)))
                null
            }
            loaded = true
            return cache
        }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(context: Context): Snapshot? {
        val p = prefs(context)
        if (!p.contains(KEY_OPENED_AT)) return null
        val held = p.getString(KEY_HELD, "").orEmpty().split(',').mapNotNull { n -> Held.entries.firstOrNull { it.name == n } }.toSet()
        return Snapshot(
            bootCount = p.getInt(KEY_BOOT_COUNT, -1),
            bootWallMs = p.getLong(KEY_BOOT_WALL, 0L),
            openedAtElapsedMs = p.getLong(KEY_OPENED_AT, 0L),
            failedRuns = p.getInt(KEY_FAILED_RUNS, 0),
            held = held,
            closed = p.getString(KEY_CLOSED, null)?.let { n -> Close.entries.firstOrNull { it.name == n } },
        )
    }

    /** Kept in memory first; the file follows. `commit()` off the main thread, `apply()` on it (no disk wait on the looper): a lost apply only shortens a hold. */
    private fun save(context: Context, snap: Snapshot) {
        cache = snap
        loaded = true
        try {
            val editor = prefs(context).edit()
                .putInt(KEY_BOOT_COUNT, snap.bootCount).putLong(KEY_BOOT_WALL, snap.bootWallMs).putLong(KEY_OPENED_AT, snap.openedAtElapsedMs)
                .putInt(KEY_FAILED_RUNS, snap.failedRuns).putString(KEY_HELD, snap.held.joinToString(",") { it.name })
                .putString(KEY_CLOSED, snap.closed?.name)
            if (Looper.myLooper() == Looper.getMainLooper()) editor.apply() else if (!editor.commit()) throw java.io.IOException("commit returned false")
        } catch (e: Exception) {
            say(context, SafeLine.of(SystemLines.SW_WINDOW_NOT_SAVED, Arg.failure(e)))
        }
    }

    // ---- opening ----

    /**
     * Opens this boot's window unless it already has one. True when opened now. A second call in the same boot (the Android 16 repeat of
     * BOOT_COMPLETED, an app restart) opens nothing and says so once per process.
     */
    fun openWindow(context: Context, by: OpenedBy): Boolean = synchronized(lock) {
        val existing = current(context)
        if (existing != null) {
            if (saidOnce.add("not_reopened")) say(context, SafeLine.of(SystemLines.SW_NOT_REOPENED, Arg.code(by)))
            return false
        }
        val count = bootCountOf(context)
        val elapsed = elapsedNow()
        if (count < 0) say(context, SafeLine.of(SystemLines.SW_BOOT_ID_FALLBACK))
        save(context, Snapshot(count, wallNow() - elapsed, elapsed, failedRuns = 0, held = emptySet(), closed = null))
        saidOnce.clear()
        say(
            context,
            SafeLine.of(SystemLines.SW_OPENED, Arg.code(by), Arg.code(if (count >= 0) BootIdBy.BOOT_COUNT else BootIdBy.WALL_CLOCK), Arg.seconds(StartupWindowPolicy.HARD_CAP_MS / 1000)),
        )
        true
    }

    private enum class BootIdBy { BOOT_COUNT, WALL_CLOCK }

    /**
     * The app-start opener (design section 5.4): the first main-process sighting of an UNLOCKED user in a boot that no window was opened for. A phone left
     * locked for hours must not use the window up (bring-up cannot start before the unlock), so it counts from the unlock, not from power-on: the process
     * only runs after the unlock, and an app start long after a boot opens one only when BOOT_COMPLETED of this boot was never seen (the receiver opens it
     * otherwise). A restart of the process in a boot that has its window opens nothing. True when opened now.
     */
    fun openAtAppStart(context: Context): Boolean {
        if (current(context) != null) return false
        val unlocked = runCatching { context.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == true }.getOrDefault(false)
        val early = elapsedNow() < BootReceiver.FAKE_BOOT_UPTIME_LIMIT_MS
        val firstSighting = unlocked && !RepeatedBootBroadcast.seenThisBoot(context)
        if (!early && !firstSighting) return false
        return openWindow(context, OpenedBy.APP_START)
    }

    // ---- the gate every held notice asks ----

    /**
     * Whether the notice of [kind] for [cause] is held back. No open window: not held, posted as before. A cause start-up resolves, inside
     * the window: held, and said once per source and cause. A cause it cannot resolve: not held, and the window closes once that post is out
     * ([Gate.closeAfterPost]). A window past its own end is not held either: it is judged now ([StartupNotices.requestJudge]), which posts the ONE notice
     * for the cause, so a held site never posts a second one beside it.
     */
    fun gate(context: Context, kind: Held, cause: ReadinessNotice?, source: String): Gate {
        val snap = currentOpen(context) ?: return Gate.POST
        return when (StartupWindowPolicy.classify(cause)) {
            StartupWindowPolicy.CauseClass.NOT_DOWN -> Gate.POST
            StartupWindowPolicy.CauseClass.PROVEN -> Gate(held = false, closeAfterPost = Close.PROVEN_CAUSE)
            StartupWindowPolicy.CauseClass.STARTUP -> {
                synchronized(lock) {
                    val latest = currentOpen(context) ?: return Gate.POST
                    if (kind !in latest.held) save(context, latest.copy(held = latest.held + kind))
                }
                if (saidOnce.add("held:$source:$cause")) {
                    say(context, SafeLine.of(SystemLines.SW_HELD, Arg.code(heldSourceOf(source)), Arg.code(causeWord(cause)), Arg.seconds(ageSeconds(snap))))
                }
                if (StartupWindowPolicy.dueClose(elapsedNow() - snap.openedAtElapsedMs, snap.failedRuns) != null) StartupNotices.requestJudge(context)
                Gate(held = true, closeAfterPost = null)
            }
        }
    }

    private enum class CauseWord { UNREADABLE }

    private fun causeWord(cause: ReadinessNotice?): Enum<*> = cause ?: CauseWord.UNREADABLE

    /** The source of a held notice as a closed word: only the sources this change gates exist. */
    private enum class HeldSource { BOOT, BOOT_HELD, SHIZUKU_NO_BIND, PAIRING, WD_ASK, WD_CHECK, UNNAMED_SOURCE }

    private fun heldSourceOf(source: String): Enum<*> = HeldSource.entries.firstOrNull { it.name == source } ?: HeldSource.UNNAMED_SOURCE

    // ---- runs ----

    /** One bring-up run ended failed. Counted while the window is open; a window past its end is judged. */
    fun noteFailedRun(context: Context) {
        val after = synchronized(lock) {
            val snap = currentOpen(context) ?: return
            val next = snap.copy(failedRuns = snap.failedRuns + 1)
            save(context, next)
            next
        }
        say(context, SafeLine.of(SystemLines.SW_RUN_FAILED, Arg.count(after.failedRuns), Arg.seconds(ageSeconds(after))))
        if (StartupWindowPolicy.dueClose(elapsedNow() - after.openedAtElapsedMs, after.failedRuns) != null) StartupNotices.requestJudge(context)
    }

    // ---- closing ----

    /** Closes the window with [why] and returns what it was (null when there was no open window: closing is once). Logs the close. */
    fun close(context: Context, why: Close): Snapshot? {
        val before = synchronized(lock) {
            val snap = currentOpen(context) ?: return null
            save(context, snap.copy(closed = why))
            snap
        }
        say(context, SafeLine.of(SystemLines.SW_CLOSED, Arg.code(why), Arg.seconds(ageSeconds(before)), Arg.count(before.failedRuns)))
        return before
    }

    /** What 4720 shows while the window is open and the cause is one start-up resolves: "starting up", the truth. Otherwise [notice] as it is. */
    fun shownNotice(context: Context, notice: ReadinessNotice, ready: Boolean): ReadinessNotice {
        if (ready || notice == ReadinessNotice.STARTING) return notice
        val snap = currentOpen(context) ?: return notice
        if (StartupWindowPolicy.classify(notice) != StartupWindowPolicy.CauseClass.STARTUP) return notice
        if (StartupWindowPolicy.dueClose(elapsedNow() - snap.openedAtElapsedMs, snap.failedRuns) != null) return notice
        if (saidOnce.add("starting:$notice")) say(context, SafeLine.of(SystemLines.SW_STARTING_SHOWN, Arg.code(notice)))
        return ReadinessNotice.STARTING
    }

    internal fun say(context: Context, line: SafeLine) {
        runCatching { UsbDebuggingEvents.record(context.applicationContext, line) }
    }

    internal fun resetForTest() {
        synchronized(lock) { cache = null; loaded = false; saidOnce.clear() }
        elapsedNow = { SystemClock.elapsedRealtime() }
        wallNow = { System.currentTimeMillis() }
    }
}
