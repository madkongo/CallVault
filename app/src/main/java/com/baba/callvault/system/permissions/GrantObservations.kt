/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.permissions

import android.content.Context
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * "An update removed a permission" only when an update did (W3-G08 §5.1, #405, M3). The WRITE_SECURE_SETTINGS grant is looked at now and then
 * and the look is tied to the install it was made under (`PackageInfo.lastUpdateTime`). Two looks are kept, `previous` (the install before the
 * current one) and `current`. A loss is blamed on an update only when `previous` held the grant and this install's own look does not.
 * A phone updated from a build with no look yet has no `previous`, so it gets the neutral sentence, which is true.
 *
 * Refinement of the design table: a loss seen inside ONE install (held, then not held, same key) drops `previous`, because the earlier install
 * no longer explains it.
 *
 * Standalone mode only (Shizuku never needs the grant). Never on the call path and never in the package-replaced receiver: [observe] reads
 * the package manager and commits a small preferences file, so it runs off the main thread, from app start, the grant heal and Home's
 * off-main grant read. Anything unreadable makes no observation and says nothing about an update.
 */
object GrantObservations {
    private const val FILE = "cv_grant_obs"
    private const val KEY_PREV_KEY = "p_key"
    private const val KEY_PREV_HELD = "p_held"
    private const val KEY_CUR_KEY = "c_key"
    private const val KEY_CUR_HELD = "c_held"

    /** One look at the grant: the install it was made under and whether it was held. */
    internal data class Slot(val key: Long, val held: Boolean)

    /** What is remembered: the look under the install before this one (if any) and under this one. */
    internal data class State(val previous: Slot? = null, val current: Slot? = null)

    /** Which words the "permission missing" card shows. */
    enum class Body { OEM_SWITCH, UPDATE_REMOVED, NEUTRAL }

    /** The table of §5.1 as a pure function: same key updates `held`; a new key moves `current` to `previous`. */
    internal fun next(state: State, key: Long, held: Boolean): State {
        val current = state.current
        return when {
            current == null -> State(state.previous, Slot(key, held))
            current.key == key -> {
                // Held, then not held, under one install: that is not an update's doing.
                val previous = if (current.held && !held) null else state.previous
                State(previous, Slot(key, held))
            }
            else -> State(current, Slot(key, held))
        }
    }

    /** Whether the loss under install [key] is one an update caused: the earlier install held it and this one does not. */
    internal fun lostByUpdate(state: State, key: Long): Boolean {
        val current = state.current ?: return false
        val previous = state.previous ?: return false
        return current.key == key && !current.held && previous.held
    }

    /** The words for the card: the phone's own switch wins; the update sentence needs the observation; anything else is neutral. */
    internal fun body(shellBlocked: Boolean, lostByUpdate: Boolean?): Body = when {
        shellBlocked -> Body.OEM_SWITCH
        lostByUpdate == true -> Body.UPDATE_REMOVED
        else -> Body.NEUTRAL
    }

    private val lock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun installKey(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime

    private fun read(context: Context): State {
        val p = prefs(context)
        val previous = if (p.contains(KEY_PREV_KEY)) Slot(p.getLong(KEY_PREV_KEY, 0L), p.getBoolean(KEY_PREV_HELD, false)) else null
        val current = if (p.contains(KEY_CUR_KEY)) Slot(p.getLong(KEY_CUR_KEY, 0L), p.getBoolean(KEY_CUR_HELD, false)) else null
        return State(previous, current)
    }

    /** Off the main thread: reads the package manager and commits. An unreadable install or store makes no observation, and says so once per process. */
    fun observe(context: Context) {
        try {
            val key = installKey(context)
            val held = AdbShell.hasWriteSecureSettings(context)
            synchronized(lock) {
                val before = read(context)
                val after = next(before, key, held)
                if (after == before) return  // nothing new: no write on every connect
                val e = prefs(context).edit().clear()
                after.previous?.let { e.putLong(KEY_PREV_KEY, it.key).putBoolean(KEY_PREV_HELD, it.held) }
                after.current?.let { e.putLong(KEY_CUR_KEY, it.key).putBoolean(KEY_CUR_HELD, it.held) }
                if (!e.commit()) throw IllegalStateException("commit")
            }
        } catch (e: RuntimeException) {
            tellOnce(context, e)
        }
    }

    /** Off the main thread. False when nothing says an update caused it, including every unreadable case. */
    fun lostByThisUpdate(context: Context): Boolean = try {
        lostByUpdate(read(context), installKey(context))
    } catch (e: RuntimeException) {
        tellOnce(context, e)
        false
    }

    private val told = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun tellOnce(context: Context, e: RuntimeException) {
        if (told.compareAndSet(false, true)) UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.GRANT_OBSERVATION_FAILED, Arg.cls(e)))
    }

    internal fun forgetForTest() = told.set(false)

    internal fun toldForTest(): Boolean = told.get()
}
