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
     * call-session manager instead of a fire-and-forget service start. Answers true when it ended an app call it held, false when it
     * held none (so nothing was ended there, review L3), null when called off the main thread and posted (not known yet).
     */
    @Volatile
    internal var abortForCarrierCall: (() -> Boolean?)? = null

    fun snapshot(): Snapshot = current

    /**
     * What the app-call path did, each stamped with elapsedRealtime and kept across calls (never cleared at a call's end), so the
     * #469 hand-off can tell at the call's END whether the app-call recorder took the call at any time, including after its 3 s
     * wait ([AppCallMissWatch]). Null means never. Each stamp is its own field: a later write of "now" wins, so a stamp written from
     * two threads can never go back in time in a way that matters ("at or after the hand-off began" is all a reader asks).
     *
     * @param armedAtMs the detector took an app call (its rules say record, or ask).
     * @param excludedAtMs the user's own rule kept an app call from being recorded: the master switch, app calls off, a switched-off
     *   app (skip confirmed), an ignored caller.
     * @param recordingAtMs the app-call recorder's capture opened.
     * @param receiverToldAtMs the app-call path told the user about the call itself, or took over telling them at its end: its own
     *   missed-call notice (whether posted or deliberately kept quiet by its policy), a start that found no recorder (reported at its
     *   end), or the "Ask me" prompt.
     */
    data class Marks(val armedAtMs: Long?, val excludedAtMs: Long?, val recordingAtMs: Long?, val receiverToldAtMs: Long?)

    @Volatile private var armedAtMs: Long? = null
    @Volatile private var excludedAtMs: Long? = null
    @Volatile private var recordingAtMs: Long? = null
    @Volatile private var receiverToldAtMs: Long? = null

    fun marks(): Marks = Marks(armedAtMs, excludedAtMs, recordingAtMs, receiverToldAtMs)

    /** A switched-off app (skip confirmed) or an ignored caller: the user's per-app rule decided (#469 end-of-call notice). */
    internal fun onExcludedByAppRule(atMs: Long) {
        excludedAtMs = atMs
    }

    /** The app-call capture opened. */
    internal fun onRecording(atMs: Long) {
        recordingAtMs = atMs
    }

    /** The app-call path told the user itself, or will at the call's end (see [Marks.receiverToldAtMs]). */
    internal fun onReceiverTold(atMs: Long) {
        receiverToldAtMs = atMs
    }

    internal fun onRegistered() {
        current = current.copy(registered = true)
    }

    internal fun onUnregistered() {
        current = IDLE
        AppCallMissWatch.onReceiverLetGo()
    }

    internal fun onArmed(callDetectedAtMs: Long) {
        current = Snapshot(registered = true, phase = Phase.ARMED, callDetectedAtMs = callDetectedAtMs)
        armedAtMs = callDetectedAtMs
    }

    internal fun onExcludedByRule(callDetectedAtMs: Long) {
        current = Snapshot(registered = true, phase = Phase.EXCLUDED_BY_RULE, callDetectedAtMs = callDetectedAtMs)
        excludedAtMs = callDetectedAtMs
    }

    /** The detector let go of its call (its debounced end, a carrier abort, or its stop). A #469 decision waiting for it runs now. */
    internal fun onCallOver() {
        val now = current
        current = Snapshot(registered = now.registered, phase = Phase.IDLE, callDetectedAtMs = 0L)
        AppCallMissWatch.onReceiverLetGo()
    }

    /** Test hook: back to a cold process. */
    internal fun resetForTest() {
        current = IDLE
        abortForCarrierCall = null
        armedAtMs = null
        excludedAtMs = null
        recordingAtMs = null
        receiverToldAtMs = null
    }
}
