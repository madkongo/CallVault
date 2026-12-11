/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

/**
 * Whether a recorder-down alert (4716) is up (design W3-G07 §3.3), so Home never reads Ready under it: with it set, a STARTING
 * recorder is "Recording is down". Set by [RecorderDownAlertRunner] when its alert is due (shown or not: the recorder has been down
 * past the grace either way) and by [com.baba.callvault.system.health.SilentFailureNotifier.warnRecorderDownNow] when it posts;
 * cleared with the alert (the runner's CLEAR, the keep-alive stopping, `clearRecorderUnavailable`). A StateFlow (G07-B r2 M1), so an
 * open Home recomputes the moment it changes. A new process starts false and is seeded once from the notifications still on
 * screen ([seedFromActiveNotifications], r2 L2).
 */
object RecorderDownState {
    private val _alerted = kotlinx.coroutines.flow.MutableStateFlow(false)
    val alertedFlow: kotlinx.coroutines.flow.StateFlow<Boolean> = _alerted
    var alerted: Boolean
        get() = _alerted.value
        set(value) { _alerted.value = value }

    private val seeded = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Once per process, off the main thread (a binder call): a 4716 alert that outlived the process that posted it sets the state
     * again. Unreadable or absent: nothing is invented.
     */
    fun seedFromActiveNotifications(context: android.content.Context) {
        if (!seeded.compareAndSet(false, true)) return
        if (com.baba.callvault.system.health.SilentFailureNotifier.isRecorderDownAlertShown(context) == true) _alerted.compareAndSet(false, true)
    }

    internal fun resetForTest() {
        _alerted.value = false
        seeded.set(false)
    }
}

/** Which surface posted a recorder-down alert (design W3-G07 §3.1); named on its always-on line. */
enum class DownSource {
    /** BOOT_HELD is the old 90 s Wi-Fi hold, replaced by the start-up window (BabApps #538); kept so old log lines still name it. */
    BOOT, BOOT_HELD, SHIZUKU_DIED, SHIZUKU_NO_BIND,

    /** BabApps #538: the start-up window ended and this is the one notice for its cause; never held by the window. */
    STARTUP_END,
}
