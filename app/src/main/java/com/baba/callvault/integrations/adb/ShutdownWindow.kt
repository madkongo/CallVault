/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * "The phone is shutting down" (BabApps #408). Some phones write Wireless debugging off during shutdown (HyperOS, One UI 8,
 * Pixel 10 on Android 17). That is Android's doing, never the user's: attributed to the user it would persist the user-off
 * flag and nothing would bring the recorder back after the reboot.
 *
 * Opened by [ShutdownWdReceiver] the moment ACTION_SHUTDOWN arrives (the system sends it only once the shutdown cannot be
 * cancelled). Held in memory and, with commit(), on disk stamped with the boot, because the process may be killed while the
 * observer still has a settle step to run. The window is short: a phone that somehow kept running must not read the user's later
 * off as Android's, since that would switch the switch back on against the user.
 */
object ShutdownWindow {
    private const val KEY_BOOT = "sw_boot_count"
    private const val KEY_AT = "sw_elapsed_ms"
    const val WINDOW_MS = 60_000L

    @Volatile private var openedAtMs = NOT_OPEN
    private const val NOT_OPEN = Long.MIN_VALUE

    /**
     * Marks the window open now. Durable (commit), and deliberately on the main thread (the receiver's): the file is tiny and
     * ShutdownThread kills the process soon after the broadcast, so a write handed to another thread could be lost, and the
     * window would then be missing exactly when it is needed. The in-memory copy is set first, so the observer sees it at once.
     */
    fun open(context: Context, nowMs: Long = SystemClock.elapsedRealtime()) {
        openedAtMs = nowMs
        AdbWriteBlockStore.prefs(context).edit().putInt(KEY_BOOT, bootCount(context)).putLong(KEY_AT, nowMs).commit()
    }

    fun isOpen(context: Context, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val mem = openedAtMs
        if (mem != NOT_OPEN && nowMs - mem in 0..WINDOW_MS) return true
        val p = AdbWriteBlockStore.prefs(context)
        val at = p.getLong(KEY_AT, NOT_OPEN)
        if (at == NOT_OPEN) return false
        val boot = p.getInt(KEY_BOOT, -1)
        val now = bootCount(context)
        // Another boot: the record is history. Where boot_count is unavailable the elapsed clock (which restarts at boot) decides.
        if (boot >= 0 && now >= 0 && boot != now) return false
        return nowMs - at in 0..WINDOW_MS
    }

    /** Debug forget and tests: the window closes. */
    fun close(context: Context) {
        openedAtMs = NOT_OPEN
        AdbWriteBlockStore.prefs(context).edit().remove(KEY_BOOT).remove(KEY_AT).commit()
    }

    /** Tests: a new process has only the stored copy. */
    internal fun forgetMemoryForTest() { openedAtMs = NOT_OPEN }

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)
}
