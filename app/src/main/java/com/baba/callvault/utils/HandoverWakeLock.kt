/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.UUID

internal class HandoverWakeLock {
    class Ticket(val id: UUID, val name: String, val tags: Set<String>) {
        var release: (() -> Unit)? = null
    }

    private val owners = mutableMapOf<UUID, Ticket>()
    private val monitor = ForegroundRegistry.joinLock

    // A pending ticket owns no release callback. If detached, only its acquirer can release.
    fun reserve(id: UUID, name: String, tags: Set<String>): Ticket {
        val ticket = Ticket(id, name, tags)
        val old = synchronized(monitor) { owners.put(id, ticket)?.release }
        old?.invoke()
        return ticket
    }

    fun acquire(ticket: Ticket, take: () -> (() -> Unit)) {
        if (!synchronized(monitor) { owners[ticket.id] === ticket }) return
        var acquired = false
        try {
            val release = take()
            acquired = true
            val retained = synchronized(monitor) {
                (owners[ticket.id] === ticket).also { if (it) ticket.release = release }
            }
            if (!retained) release()
        } finally {
            if (!acquired) discard(ticket)
        }
    }

    fun discard(ticket: Ticket) = detach { it === ticket }.forEach { it() }

    fun take(context: Context, ticket: Ticket) {
        try {
            acquire(ticket) {
                val power = checkNotNull(context.getSystemService(PowerManager::class.java))
                val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "callvault:trigger-handoff:" + ticket.id)
                lock.setReferenceCounted(false)
                val handler = Handler(Looper.getMainLooper())
                val expiry = Runnable { discard(ticket) }
                val release: () -> Unit = {
                    handler.removeCallbacks(expiry)
                    try {
                        if (lock.isHeld) lock.release()
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Handover release failed: ${e.javaClass.simpleName}")
                    }
                }
                try {
                    lock.acquire(TIMEOUT_MS)
                    check(handler.postDelayed(expiry, TIMEOUT_MS))
                } catch (e: Exception) {
                    release()
                    throw e
                }
                release
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Handover failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        val shared = HandoverWakeLock()
        private const val TAG = "CV:Handover"
        private const val TIMEOUT_MS = 600_000L
    }

    fun detach(matches: (Ticket) -> Boolean): List<() -> Unit> = synchronized(monitor) {
        owners.values.filter(matches).mapNotNull { owners.remove(it.id)?.release }
    }

    fun release(id: UUID) = detach { it.id == id }.forEach { it() }
    fun size() = synchronized(monitor) { owners.size }
}
