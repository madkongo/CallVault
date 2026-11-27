/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * What the in-process app-call detector ([VoipCallDetector]) has taken on, readable from any thread (BabApps #469, DESIGN-CHECKLIST Q34).
 *
 * The phone-call service used to stand down for an app call on the audio mode alone. When the process had been started cold by the
 * call broadcast, no detector was running, nobody recorded the WhatsApp call, and nothing said so. A stand-down now needs a proven
 * receiver: the app-call recorder recording, or the detector registered AND holding an episode for the call that is up now. This
 * object is that proof. It lives in the app process with the keep-alive that hosts the detector, so a cold process reads "not
 * registered", which is exactly the case the hand-off exists for.
 *
 * Written only by the detector, on the main thread; read by the phone-call service and the call-session manager on any thread. Each
 * change publishes one immutable [Snapshot] (checklist 9).
 */
object VoipArmState {

    enum class Phase {
        /** No app call is held by the detector (none seen, or the last one ended). */
        IDLE,

        /** The detector holds an app call and began its episode: the user's rules say record it, or ask. */
        ARMED,

        /** The detector saw the app call and the user's own settings keep it from being recorded (master switch off, app calls off). */
        EXCLUDED_BY_RULE,
    }

    /**
     * @param registered the detector is watching the audio mode (its listeners are registered).
     * @param callDetectedAtMs elapsedRealtime when the held call was detected; 0 when [phase] is IDLE.
     */
    data class Snapshot(val registered: Boolean, val phase: Phase, val callDetectedAtMs: Long)

    private val IDLE = Snapshot(registered = false, phase = Phase.IDLE, callDetectedAtMs = 0L)

    @Volatile
    private var current: Snapshot = IDLE

    /**
     * The detector's own abort for "a carrier call was answered" (sweep H3), set while it is registered. Called in process by the
     * call-session manager instead of a fire-and-forget service start; it posts to the detector's main thread.
     */
    @Volatile
    internal var abortForCarrierCall: (() -> Unit)? = null

    fun snapshot(): Snapshot = current

    internal fun onRegistered() {
        current = current.copy(registered = true)
    }

    internal fun onUnregistered() {
        current = IDLE
    }

    internal fun onArmed(callDetectedAtMs: Long) {
        current = Snapshot(registered = true, phase = Phase.ARMED, callDetectedAtMs = callDetectedAtMs)
    }

    internal fun onExcludedByRule(callDetectedAtMs: Long) {
        current = Snapshot(registered = true, phase = Phase.EXCLUDED_BY_RULE, callDetectedAtMs = callDetectedAtMs)
    }

    internal fun onCallOver() {
        val now = current
        current = Snapshot(registered = now.registered, phase = Phase.IDLE, callDetectedAtMs = 0L)
    }

    /** Test hook: back to a cold process. */
    internal fun resetForTest() {
        current = IDLE
        abortForCarrierCall = null
    }
}
