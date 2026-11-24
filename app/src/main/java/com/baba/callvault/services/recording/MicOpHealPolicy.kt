/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * When [MicOpAutoHeal] may replace the recorder daemon to clear a stuck microphone indicator.
 *
 * The dot costs no audio — nothing is recording while it shows. A daemon that is ended at the wrong moment, or that
 * cannot be brought back, costs a real call. So the default here is to do nothing, and every rule names a way the heal
 * could do more harm than the dot.
 *
 * Pure, so each rule is tested on its own.
 */
object MicOpHealPolicy {

    /**
     * After a heal, how long before another is allowed.
     *
     * If the op survives a replacement it belongs to something else running as shell; without this, every call would
     * end with the daemon being replaced for nothing.
     */
    const val COOLDOWN_MS: Long = 10 * 60_000L

    enum class Decision {
        /** Try to clear it; see [nextStep] for the order. */
        HEAL,

        /** The indicator is not stuck. */
        NOTHING_HELD,

        /** A call or recording is running; the op may be the recording itself, and ending the daemon would end it. */
        CALL_ACTIVE,

        /** Healed recently; see [COOLDOWN_MS]. */
        COOLING_DOWN,

        /**
         * No microphone op is running, but a capture is still registered with the recorder (or its handoff record is held), or
         * the app still holds a handoff proxy, and nothing is recording. The op was stopped and the record never released: other
         * apps record silence until it is. Only the in-place release runs (BabApps #414); nothing is ended unless it fails.
         */
        RELEASE_STRAY,

    }

    /** The things the heal can do, in the order [nextStep] tries them. */
    enum class Step {
        /** Ask the recorder to stop and release every capture it opened; nothing is ended, no way back needed. */
        RELEASE_IN_PLACE,

        /** Standalone: the recorder starts its own successor with no ADB; the old one is cleared when it arrives. */
        SELF_RESPAWN,

        /** Shizuku mode: retire the Shizuku-hosted recorder and start a fresh one. */
        SHIZUKU_REPLACE,

        /** Nothing more can be tried: say why. */
        GIVE_UP,
    }

    /**
     * What to try next. Releasing in place always goes first, since it ends nothing. If the op survives it:
     *  - another process of the recorder's uid holds it (standalone): ending ours cannot help, give up and say so;
     *  - Shizuku mode: the existing replace path, when Shizuku runs;
     *  - standalone: the recorder respawns itself (no ADB). A recorder that cannot (an older build without the call) is
     *    left running: the old end-it-and-let-the-keep-alive-relaunch fallback is gone, since a relaunch may switch
     *    Wireless debugging on, and an old recorder is replaced by the update path anyway.
     * Each step is tried once.
     */
    fun nextStep(
        shizuku: Boolean,
        tried: Set<Step>,
        cause: com.baba.callvault.server.StuckCause?,
        respawnAvailable: Boolean,
        canRelaunch: Boolean,
    ): Step = when {
        Step.RELEASE_IN_PLACE !in tried -> Step.RELEASE_IN_PLACE
        shizuku -> if (Step.SHIZUKU_REPLACE !in tried && canRelaunch) Step.SHIZUKU_REPLACE else Step.GIVE_UP
        cause == com.baba.callvault.server.StuckCause.OTHER_SHELL -> Step.GIVE_UP
        respawnAvailable -> if (Step.SELF_RESPAWN !in tried) Step.SELF_RESPAWN else Step.GIVE_UP
        else -> Step.GIVE_UP
    }

    /** Why the heal stopped without clearing the indicator; each has its own message ([userMessage]). */
    enum class FailureKind { OTHER_SHELL_PROCESS, SUCCESSOR_DID_NOT_START, SHIZUKU_NOT_RUNNING, STILL_HELD_AFTER_REPLACE, MIC_OP_UNREADABLE, RECORDER_BUSY, RESPAWN_BACKING_OFF, OLD_RECORDER, OWN_CAPTURE_RUNNING, STRAYS_REMAIN }

    /** The sentence for the user (and the always-on log) naming the cause. [detail] is a pid list or a reason. */
    fun userMessage(kind: FailureKind, detail: String): String = when (kind) {
        FailureKind.OTHER_SHELL_PROCESS ->
            "The microphone indicator is on because another process on this phone (not CallVault's recorder: $detail) holds the microphone. Stopping that process clears it."
        FailureKind.SUCCESSOR_DID_NOT_START ->
            "The microphone indicator is still on: CallVault's recorder tried to restart itself to clear it, but the new recorder did not start ($detail). The current recorder keeps running and the check repeats."
        FailureKind.SHIZUKU_NOT_RUNNING ->
            "The microphone indicator is still on: CallVault would restart its Shizuku recorder to clear it, but Shizuku is not running ($detail). Start Shizuku and the check repeats."
        FailureKind.STILL_HELD_AFTER_REPLACE ->
            "The microphone indicator is still on after CallVault's recorder was restarted ($detail), so something else is holding the microphone."
        FailureKind.OWN_CAPTURE_RUNNING ->
            "The microphone indicator is still on: the CallVault own call capture is still running after the call ($detail). The check repeats."
        FailureKind.OLD_RECORDER ->
            "The microphone indicator is still on and CallVault's recorder is from an older build that cannot restart itself ($detail). The app replaces it the next time it restarts the recorder."
        FailureKind.RESPAWN_BACKING_OFF ->
            "The microphone indicator is still on; CallVault's recorder already tried to restart itself recently and waits before trying again ($detail)."
        FailureKind.STRAYS_REMAIN ->
            "CallVault could not release a leftover microphone capture ($detail). Nothing was restarted, because no microphone indicator is on; the check repeats."
        FailureKind.RECORDER_BUSY ->
            "The microphone indicator is still on, but CallVault's recorder is busy ($detail), so it was left alone. The check repeats."
        FailureKind.MIC_OP_UNREADABLE ->
            "CallVault could not read whether the microphone indicator is still held ($detail), so it stopped trying."
    }

    /**
     * Whether a failed heal is looked at again when Wi-Fi joins, Wireless debugging goes on or the screen comes on. Not
     * when another process holds the microphone: nothing we do or wait for changes that.
     */
    fun staysPending(kind: FailureKind): Boolean =
        kind != FailureKind.OTHER_SHELL_PROCESS && kind != FailureKind.STILL_HELD_AFTER_REPLACE &&
            kind != FailureKind.RESPAWN_BACKING_OFF && kind != FailureKind.OLD_RECORDER

    /** The least time between two trigger-driven re-runs of a check that failed on a leftover capture ([FailureKind.STRAYS_REMAIN]). */
    const val STRAY_RERUN_FLOOR_MS: Long = 15 * 60_000L

    /** Which events re-run a pending check. */
    enum class Trigger { WIFI_JOINED, WIRELESS_DEBUGGING_ON, SCREEN_ON }

    /** The pending check, and nothing else: set when a heal failed for a reason waiting can change ([staysPending]), taken by the next trigger. */
    class Pending {
        @Volatile private var what: String? = null

        /** When a leftover-capture check last failed; null for any other pending check. See [STRAY_RERUN_FLOOR_MS]. */
        @Volatile private var strayAtMs: Long? = null

        fun set(what: String, strayAtMs: Long? = null) { this.what = what; this.strayAtMs = strayAtMs }

        fun clear() { what = null; strayAtMs = null }

        val isPending: Boolean get() = what != null

        /** Takes the pending check for a re-run, or null when none is waiting. Taking it clears it; the re-run sets it again if still refused. */
        @Synchronized
        fun take(nowMs: Long = Long.MAX_VALUE): String? {
            val waiting = what ?: return null
            // A leftover capture that could not be released is looked at again from a trigger at most every 15 min (a call end
            // always re-runs it, not through here), so a screen that keeps coming on does not retry it each time.
            strayAtMs?.let { if (nowMs - it < STRAY_RERUN_FLOOR_MS) return null }
            what = null; strayAtMs = null
            return waiting
        }
    }

    /**
     * [shellMicOpsHeld] is the running RECORD_AUDIO ops of the recorder's uid. [strayCapturesHeld] and [appProxyHeld] are the
     * other ways a capture stays held (BabApps #414): the recorder's own registry and held handoff record, and the app's
     * handoff proxy. With no op, any of them means a leak that the in-place release can free ([Decision.RELEASE_STRAY]); the
     * replacement cooldown does not apply to it, since releasing ends nothing.
     */
    fun decide(
        shellMicOpsHeld: Int,
        callOrRecordingActive: Boolean,
        lastHealAtMs: Long?,
        nowMs: Long,
        strayCapturesHeld: Int = 0,
        appProxyHeld: Boolean = false,
    ): Decision = when {
        shellMicOpsHeld <= 0 -> when {
            strayCapturesHeld <= 0 && !appProxyHeld -> Decision.NOTHING_HELD
            callOrRecordingActive -> Decision.CALL_ACTIVE
            else -> Decision.RELEASE_STRAY
        }
        callOrRecordingActive -> Decision.CALL_ACTIVE
        lastHealAtMs != null && nowMs - lastHealAtMs < COOLDOWN_MS -> Decision.COOLING_DOWN
        else -> Decision.HEAL
    }

    /**
     * Shizuku mode: the recorder is CallVault's own Shizuku user service, started and restarted by the app (as after
     * every update), so it can be replaced whenever Shizuku itself is running. Until 2026-11-07 Shizuku mode was left
     * out ("not ours to end"), and a OnePlus CPH2747 on Android 17 in Shizuku mode had to stop CallVault by hand to
     * clear the microphone after some calls.
     */
    fun canRelaunchShizuku(shizukuReady: Boolean): Boolean = shizukuReady
}
