/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.system.storage.repair.CaptureClock
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.atomic.AtomicBoolean

/**
 * N2-124 (design G07 §2.2): a refused keep-alive start from app start queues a retry chain (KEEP), but the chain ends after
 * 5 refusals, so every later process start (folder watch, sync, update check) began a new one: a refused WorkManager wake
 * every ~3 min for as long as the keep-alive stays down (📐 ≈ 480 a day).
 *
 * Remembered: a retry refused with NO exemption at all (no battery exemption, no overlay), keyed by
 * `(BOOT_COUNT, exemption state)`. While both match, app start queues no new chain: the platform will refuse it the same way.
 * 4741 is up (or posted by the settle check), and the backup alarm keeps looking at its back-off. A new boot, a changed
 * exemption or any successful keep-alive start drops the memory; an unreadable boot count or prefs keep today's behaviour.
 *
 * One writer: this object, always on a worker thread (the retry worker, the keep-alive worker), with `commit()`.
 */
internal object KeepAliveGiveUp {

    private const val TAG = "CV:KeepAliveGiveUp"
    private const val PREFS = "cv_keepalive_giveup"
    private const val KEY_BOOT = "boot_count"
    private const val KEY_EXEMPT = "exempt_key"

    data class Memory(val bootCount: Int, val exemptKey: String)

    enum class Decision { QUEUE, SKIP, DROP_NEW_EXEMPTION, DROP_NEW_BOOT, QUEUE_BOOT_UNREADABLE, QUEUE_PREFS_UNREADABLE }

    /** The §2.2 table. [stored] fails when the prefs cannot be read. */
    fun decide(stored: Result<Memory?>, bootCount: Int, exemptKey: String): Decision {
        if (stored.isFailure) return Decision.QUEUE_PREFS_UNREADABLE
        val memory = stored.getOrNull() ?: return Decision.QUEUE
        return when {
            bootCount < 0 -> Decision.QUEUE_BOOT_UNREADABLE
            memory.bootCount != bootCount -> Decision.DROP_NEW_BOOT
            memory.exemptKey != exemptKey -> Decision.DROP_NEW_EXEMPTION
            else -> Decision.SKIP
        }
    }

    /** Only a refusal with no exemption of any kind on a known boot is remembered; anything unknown is not. */
    fun shouldRemember(bootCount: Int, battery: Boolean?, overlay: Boolean?): Boolean =
        bootCount >= 0 && battery == false && overlay != true

    /** The exemption state that decides whether Android may let a background start through. */
    fun exemptKey(battery: Boolean?, overlay: Boolean?): String = "b=${tri(battery)};o=${tri(overlay)}"

    private fun tri(v: Boolean?) = when (v) { true -> "true"; false -> "false"; null -> "unknown" }

    private fun currentKey(context: Context): Pair<Boolean?, Boolean?> =
        KeepAliveAppStartGate.exemptNow(context) to KeepAliveAppStartGate.canDrawOverlaysNow(context)

    /** A retry was refused (the retry worker's thread): remembers it when nothing at all could have let it through. */
    fun noteRefusedRetry(context: Context) {
        val boot = CaptureClock.bootCount(context)
        val (battery, overlay) = currentKey(context)
        if (!shouldRemember(boot, battery, overlay)) return
        val ok = runCatching { prefs(context).edit().putInt(KEY_BOOT, boot).putString(KEY_EXEMPT, exemptKey(battery, overlay)).commit() }.getOrDefault(false)
        if (!ok) log(context, "keep-alive: could not remember the refused retry; the next app start queues a chain as before")
    }

    private val skipLogged = AtomicBoolean(false)
    private val bootUnreadableLogged = AtomicBoolean(false)

    /** App start, worker thread: whether to queue the retry chain after a refused start. Writes its own lines. */
    fun mayQueueChainAtAppStart(context: Context): Boolean {
        val boot = CaptureClock.bootCount(context)
        val (battery, overlay) = currentKey(context)
        val key = exemptKey(battery, overlay)
        val stored = runCatching {
            val p = prefs(context)
            if (!p.contains(KEY_BOOT)) null else Memory(p.getInt(KEY_BOOT, -1), p.getString(KEY_EXEMPT, null) ?: "")
        }
        return when (decide(stored, boot, key)) {
            Decision.QUEUE -> true
            Decision.SKIP -> {
                if (skipLogged.compareAndSet(false, true)) {
                    log(context, "keep-alive: retry chain not re-armed: refused without any exemption earlier this boot (the backup alarm and the down notice stay)")
                }
                false
            }
            Decision.DROP_NEW_EXEMPTION -> { forget(context); log(context, "keep-alive: the exemption state changed since the refused retry; queueing the retry chain again"); true }
            Decision.DROP_NEW_BOOT -> { forget(context); true }
            Decision.QUEUE_BOOT_UNREADABLE -> {
                if (bootUnreadableLogged.compareAndSet(false, true)) log(context, "keep-alive: boot count unreadable; queueing the retry chain as before")
                true
            }
            Decision.QUEUE_PREFS_UNREADABLE -> { log(context, "keep-alive: the refused-retry memory is unreadable; queueing the retry chain as before"); true }
        }
    }

    /** Any successful keep-alive start, and a new boot or exemption: the memory goes. Worker thread; no write when empty. */
    fun forget(context: Context) {
        runCatching {
            val p = prefs(context)
            if (p.contains(KEY_BOOT) || p.contains(KEY_EXEMPT)) p.edit().remove(KEY_BOOT).remove(KEY_EXEMPT).commit()
        }.onFailure { AppLogger.w(TAG, "Could not drop the refused-retry memory: ${it.javaClass.simpleName}") }
    }

    fun forgetForTest() { skipLogged.set(false); bootUnreadableLogged.set(false) }

    private fun prefs(context: Context) = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @LegacyAlwaysOnLine
    private fun log(context: Context, line: String) {
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }
}
