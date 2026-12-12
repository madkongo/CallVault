/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * The start/stop state of one mDNS discovery, with a stop that arrives before the start is confirmed (N2-122).
 *
 * `NsdManager.discoverServices` answers on its own thread, later. A `stop()` in between found nothing registered to stop, so the
 * discovery was started a moment after the caller was done with it and ran for good, holding a multicast lock. Now that stop is
 * remembered: the late `onDiscoveryStarted` is answered with the stop that was asked for.
 */
internal class MdnsDiscoveryLifecycle {
    enum class Act { DISCOVER, STOP_NOW, NOTHING }

    private var running = false
    private var registered = false
    private var stopPending = false

    val isRunning: Boolean @Synchronized get() = running

    /** [Act.DISCOVER] to begin; [Act.NOTHING] when already running, or when a start is still in flight and is simply kept. */
    @Synchronized
    fun start(): Act {
        if (running) return Act.NOTHING
        running = true
        if (stopPending) { stopPending = false; return Act.NOTHING }
        return if (registered) Act.NOTHING else Act.DISCOVER
    }

    /** [Act.STOP_NOW] when a discovery is registered; with none confirmed yet the stop is kept for [discoveryStarted]. */
    @Synchronized
    fun stop(): Act {
        if (!running) return Act.NOTHING
        running = false
        if (registered) return Act.STOP_NOW
        stopPending = true
        return Act.NOTHING
    }

    /** `onDiscoveryStarted`: a stop asked for in the meantime is carried out now. */
    @Synchronized
    fun discoveryStarted(): Act {
        registered = true
        if (running) return Act.NOTHING
        stopPending = false
        return Act.STOP_NOW
    }

    /** `onDiscoveryStopped`. */
    @Synchronized
    fun discoveryStopped() {
        registered = false
    }
}
