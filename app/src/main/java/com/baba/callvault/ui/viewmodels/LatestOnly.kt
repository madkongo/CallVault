/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

/**
 * Overlapping reads, latest wins (G16-D round 2): each read takes a token at its start, and only the newest token's result is
 * published, so a slow older read finishing last never replaces a newer one.
 */
internal class LatestOnly<T>(private val publish: (T) -> Unit) {
    private val newest = java.util.concurrent.atomic.AtomicLong(0L)

    fun start(): Long = newest.incrementAndGet()

    fun finish(token: Long, value: T) = synchronized(this) {
        if (token == newest.get()) publish(value)
    }
}
