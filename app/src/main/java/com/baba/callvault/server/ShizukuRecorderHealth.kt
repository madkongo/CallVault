/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

/**
 * What the Shizuku recorder has done in this mode spell (design W3-G07 §3.2): how often Shizuku was running and permitted but no
 * recorder bound, and how often a recorder that did bind died again soon after. Only positive counts name a cause
 * (SHIZUKU_NO_BIND, SHIZUKU_KILLED); zero says nothing.
 *
 * Counted: [ShizukuBind.StartFailed] and [ShizukuBind.BindTimedOut] only (W3-G05 §3.4: [ShizukuBind.ModeChanged] and
 * [ShizukuBind.LockTimedOut] are not bind failures; [ShizukuBind.NotReady] is named by the status itself;
 * [ShizukuBind.StaleRetiredOut] is a stale host, not this phone refusing a bind).
 *
 * Reset by [ShizukuCounters.resetForModeChange]. A fresh binder ([onConnected]) clears the bind count and starts the 10-minute
 * window; it cannot clear the deaths, or "bound, then killed, again and again" could never be counted. A recorder that lived past
 * the window ends that run of deaths. Process-wide and synchronized: bind outcomes come from bring-up threads, deaths and connects
 * from the keep-alive.
 */
object ShizukuRecorderHealth {

    /** A death this soon after a fresh binder counts as "this phone stopped it". */
    const val DEATH_WINDOW_MS = 10 * 60_000L

    /**
     * Shizuku's own death and our recorder's death arrive as two binder deaths in either order; within this much of each other
     * they are one event, Shizuku's (G07-B r2 L5).
     */
    const val SHIZUKU_DEATH_EXPLAINS_MS = 10_000L

    data class Counts(val bindTimeouts: Int, val deathsAfterBind: Int)

    private var bindTimeouts = 0
    private var deathsAfterBind = 0
    private var boundAtMs: Long? = null
    private var lastCountedDeathAtMs: Long? = null
    private var shizukuDiedAtMs: Long? = null

    @Synchronized
    fun onBindOutcome(bind: ShizukuBind) {
        when (bind) {
            ShizukuBind.StartFailed, ShizukuBind.BindTimedOut -> bindTimeouts++
            ShizukuBind.ReadyBound -> bindTimeouts = 0
            else -> Unit
        }
    }

    /** A fresh recorder binder arrived. */
    @Synchronized
    fun onConnected(nowMs: Long) {
        bindTimeouts = 0
        boundAtMs = nowMs
    }

    /** The recorder this process held died. A death with no bind seen by this process is unknown: not counted. */
    @Synchronized
    fun onRecorderDied(nowMs: Long) {
        val at = boundAtMs ?: return
        val age = nowMs - at
        if (age < 0) return
        boundAtMs = null
        // Shizuku died just before: its own death took our recorder with it. That is SHIZUKU_NOT_RUNNING, never KILLED.
        val shizukuDied = shizukuDiedAtMs
        if (shizukuDied != null && nowMs - shizukuDied in 0..SHIZUKU_DEATH_EXPLAINS_MS) return
        if (age <= DEATH_WINDOW_MS) {
            deathsAfterBind++
            lastCountedDeathAtMs = nowMs
        } else {
            deathsAfterBind = 0
        }
    }

    /**
     * Shizuku's server died (its binder): a recorder death counted just before is taken back, and one that follows soon is not
     * counted. KILLED is only our user service dying while Shizuku runs (G07-B r2 L5, coordinator decision).
     */
    @Synchronized
    fun onShizukuDied(nowMs: Long) {
        shizukuDiedAtMs = nowMs
        boundAtMs = null
        val counted = lastCountedDeathAtMs
        if (counted != null && nowMs - counted in 0..SHIZUKU_DEATH_EXPLAINS_MS && deathsAfterBind > 0) {
            deathsAfterBind--
            lastCountedDeathAtMs = null
        }
    }

    @Volatile private var retiresThisBoot = 0

    /** The probe's persisted retire count for this boot (design §16.1, MED-3): never cleared by a connect or a mode change. */
    fun onRetiresThisBoot(n: Int) { retiresThisBoot = n }

    /** The probe stopped retiring this boot (3 retires): derived from the saved count, not a flag a connect can clear. */
    fun probeStoodDown(): Boolean = retiresThisBoot >= ShizukuHostProbe.RETIRE_CAP_PER_BOOT

    /** The recorder died of the probe's own retire: not "this phone stopped it" (§15.3). */
    @Synchronized
    fun onRecorderRetiredByProbe() { boundAtMs = null }

    /** The host CallVault destroyed on purpose, by binder, and when: its death is the retire's own (BabApps #519). */
    private data class OurRetire(val binder: android.os.IBinder, val atMs: Long)

    @Volatile private var ourRetire: OurRetire? = null

    /**
     * CallVault is about to destroy its own recorder host (a stale host after an install over, [RecorderBackend.retireShizukuService]).
     * Its death is not "this phone stopped it" and must not count toward SHIZUKU_KILLED. Matched by BINDER and within the probe's own
     * retire window ([ShizukuHostProbe.OWN_RETIRE_WINDOW_MS]), the way the probe's retire is, so it is right in either order of the
     * rebind and the death, and a real kill of any other binder still counts (BabApps #519 round 2).
     */
    fun onRecorderRetiredByUs(binder: android.os.IBinder?, nowMs: Long) { if (binder != null) ourRetire = OurRetire(binder, nowMs) } // no host named: a pending mark stays

    /** True when a death of [binder] at [nowMs] is the retire CallVault made itself: same binder, soon after. */
    fun isOurRetireDeath(binder: android.os.IBinder?, nowMs: Long): Boolean {
        val own = ourRetire ?: return false
        return binder != null && own.binder === binder && nowMs - own.atMs in 0..ShizukuHostProbe.OWN_RETIRE_WINDOW_MS
    }

    internal fun forgetRetiresForTest() { retiresThisBoot = 0 }

    @Synchronized
    fun counts(): Counts = Counts(bindTimeouts, deathsAfterBind)

    /** Everything starts again: one call clears every field (G05-D's later fields belong here too). */
    @Synchronized
    fun reset() {
        bindTimeouts = 0
        deathsAfterBind = 0
        boundAtMs = null
        lastCountedDeathAtMs = null
        shizukuDiedAtMs = null
        ourRetire = null
    }
}
