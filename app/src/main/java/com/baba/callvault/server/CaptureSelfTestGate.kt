/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicBoolean

/**
 * When the capture self-test may run (W3-G15 §4.2, carry M2). The test arms the VoIP policy, opens a second MIC capture and plays a
 * tone as voice communication, so it must never run while a call is up: a second voice capture silently drops the user's own side.
 *
 * It refuses on what the recorder already knows: a capture running, the policy already armed (a call may be about to start), the
 * audio mode a call mode, or the mode unreadable (an unknown is not "idle"). Nothing here blocks a call: a start is never refused
 * for the test's sake, the test gives way instead ([noteRealArm] and [CaptureSelfTest]'s re-checks).
 */
internal object CaptureSelfTestGate {

    enum class Refusal(val word: String) {
        CAPTURE_RUNNING("capture-running"),
        POLICY_ARMED("policy-armed"),
        CALL_MODE("call-mode"),
        MODE_UNKNOWN("mode-unknown"),
        BUSY("busy"),
    }

    private const val MODE_NORMAL = 0

    private val running = AtomicBoolean(false)
    private val armLock = Any()
    @Volatile private var realArm = false

    fun refusal(captureRunning: Boolean, policyArmed: Boolean, audioMode: Int?): Refusal? = when {
        captureRunning -> Refusal.CAPTURE_RUNNING
        policyArmed -> Refusal.POLICY_ARMED
        audioMode == null -> Refusal.MODE_UNKNOWN
        audioMode != MODE_NORMAL -> Refusal.CALL_MODE
        else -> null
    }

    /** One self-test at a time; a run that is entered starts with no real arm seen. */
    fun tryEnter(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        realArm = false
        return true
    }

    /** Whether a self-test is in flight (between [tryEnter] and [leave]). */
    fun isRunning(): Boolean = running.get()

    fun leave() {
        running.set(false)
    }

    /** The app armed the policy for real (a call is coming): a self-test in flight stops and leaves the arm in place. */
    fun noteRealArm() {
        if (running.get()) realArm = true
    }

    /**
     * Runs [step] holding the arm lock. The self-test's "was it armed before me, then arm" and the real arm's "note it, then arm" are each
     * one step under it, so a real arm cannot fall between the test's check and its arm and have its policy disarmed (G15-C2).
     */
    fun <T> armingStep(step: () -> T): T = synchronized(armLock, step)

    fun realArmSeen(): Boolean = realArm

    /** Only the policy the test armed itself, and only while no capture runs and no real arm or start was noted: otherwise it is a call's. */
    fun mayDisarm(armedHere: Boolean, captureRunning: Boolean): Boolean = armedHere && !captureRunning && !realArm

    fun forgetForTest() {
        running.set(false)
        realArm = false
    }
}
