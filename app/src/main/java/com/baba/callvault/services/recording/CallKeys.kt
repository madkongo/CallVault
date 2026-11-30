/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The calls that are live right now, one key per call per route, and which of them have already alerted on the error channel
 * (W3-G12 §4.1, "one alert per call, both ways"). Process memory only: a key left by a crash is replaced by the next call's start on
 * the same route, and a post with no live key behaves as it does today. A key is the call's start time (epoch ms, bumped when two
 * calls start in the same millisecond), so "Call at <time>" can be read from it.
 */
object CallKeys {

    private val lock = Any()
    private val live = HashMap<NoticeRoute, Long>()
    private val alerted = HashSet<Long>()
    private var lastKey = 0L

    /** A call on [route] has started: its key replaces any key left on that route. */
    fun begin(route: NoticeRoute, now: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        val key = if (now > lastKey) now else lastKey + 1
        lastKey = key
        live.put(route, key)?.let { alerted.remove(it) }
        key
    }

    /** The call [key] on [route] is over (its end notice has been posted, or it ended with none). A newer call's key is left alone. */
    fun end(route: NoticeRoute, key: Long? = null) = synchronized(lock) {
        val current = live[route] ?: return@synchronized
        if (key != null && key != current) return@synchronized
        live.remove(route)
        alerted.remove(current)
        Unit
    }

    /** The live key of [route], or null when no call is live there. */
    fun current(route: NoticeRoute): Long? = synchronized(lock) { live[route] }

    /** Would a post on [route] be allowed to alert now? Marks nothing: the mark is [tryAlert], taken once the alert was delivered. */
    fun mayAlert(route: NoticeRoute): Boolean = synchronized(lock) {
        val key = live[route] ?: return@synchronized true
        key !in alerted
    }

    /**
     * May a post on the error channel alert now? True when no call is live (as today) or none of the calls it concerns has alerted yet,
     * and then every one of them is marked alerted. [route] null concerns every live call (a free-space or folder notice).
     */
    fun tryAlert(route: NoticeRoute?): Boolean = synchronized(lock) {
        val keys = if (route == null) live.values.toList() else listOfNotNull(live[route])
        if (keys.isEmpty()) return@synchronized true
        if (keys.any { it in alerted }) return@synchronized false
        alerted.addAll(keys)
        true
    }

    internal fun resetForTest() = synchronized(lock) {
        live.clear()
        alerted.clear()
        lastKey = 0L
    }
}
