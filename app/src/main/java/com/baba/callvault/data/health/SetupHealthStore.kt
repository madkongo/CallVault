/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import androidx.core.content.edit

/** Why a call failed to produce a usable recording. Persisted by name; unknown names read as null. */
/**
 * Why a call failed to produce a usable recording.
 *
 * [EMPTY_FILE] and [NO_AUDIO] are deliberately separate. Zero bytes means nothing was ever written;
 * a header-only file means the recorder started, produced a container, and captured no samples. They
 * have different causes and the status card should not blur them.
 */
enum class FailureReason {
    EMPTY_FILE, NO_AUDIO, DAEMON_DIED, ONE_SIDED, HANDOFF_ENDED, HANDOFF_UNFINISHED,

    /** A full-length carrier recording whose every channel stayed silent (review N28); the file is kept. */
    NO_SOUND,
    NO_SOUND_BLUETOOTH,

    /** The quick-settings Microphone access toggle was off (BabApps #409). */
    NO_SOUND_MIC_OFF,

    /** Another app (call screening, a call assistant, a voice assistant) was recording during the call (BabApps #410). */
    NO_SOUND_OTHER_APP,
    PART_SILENT,

    /**
     * Sound was heard, then the Microphone access toggle was off for the rest of the call, so part of it is silent
     * (BabApps #409, #432). Named apart from [PART_SILENT] because the cause is known and the fix is one switch.
     */
    PART_SILENT_MIC_OFF,

    /**
     * One side of a connected two-channel call was exact digital zero for the whole call while the other side had sound,
     * and no mute or hold covered it (BabApps #432, owner decision Q1): a lost side, never Verified.
     */
    SIDE_LOST,

    /** The OTHER person's side was exact zero for the whole connected call while yours had sound (BabApps #432). */
    OTHER_SIDE_LOST,

    /**
     * One side of a connected two-channel carrier call was exact zero for the whole call while the other had sound, and which side it
     * is is NOT known: the OEM decides which channel is which and the app only learns it later (BabApps #432). Never says whose.
     */
    ONE_SIDE_LOST,

    /** Your side was exact zero for the whole call, with Microphone access off, while the other person was heard (BabApps #432). */
    OWN_SIDE_MIC_OFF,

    /** The phone closed CallVault mid-call; the part recorded before that was saved (backlog #4). */
    CUT_OFF,

    /**
     * CallVault itself crashed mid-call (Android's exit record says CRASH / CRASH_NATIVE); the part
     * recorded before that was saved. Worded apart from [CUT_OFF] because "your phone closed
     * CallVault" blames the wrong party (BabApps item 104).
     */
    CUT_OFF_CRASH,
}

/**
 * Everything the status card knows about whether recording actually works. All timestamps are epoch
 * millis; 0 means "never".
 */
data class HealthFacts(
    val lastVerifiedAt: Long = 0L,
    /** The last call whose file was finished and of real size but could not be measured (BabApps #432); 0 never. */
    val lastRecordedAt: Long = 0L,
    /** Consecutive recorded calls that went through a path that cannot be measured at all (scrcpy, an older recorder). */
    val unmeasuredStreak: Int = 0,
    /** The last recorded call's takeover gap in whole seconds (0 none) and whether the audio after it was never checked (G02-D2, r3 H3). */
    val lastRecordedGapSeconds: Int = 0,
    val lastRecordedGapUnchecked: Boolean = false,
    val verifiedFingerprint: String? = null,
    val lastFailureAt: Long = 0L,
    val lastFailureReason: FailureReason? = null,
    val lastFailureLabel: String? = null,
    /** When the failed call started (epoch ms; 0 = unknown, e.g. stored before this was kept), so the card can name that call, not "the last" one. */
    val lastFailureCallAt: Long = 0L,
    /** For the cut-off reasons: how much audio the saved part holds, in ms; 0 when unknown. */
    val lastFailureSavedMillis: Long = 0L,
    val lastGapAt: Long = 0L,
    val lastGapLabel: String? = null,
    /**
     * A call the user expected recorded started while [lastNotReadyPrerequisite] was missing — a
     * USER-OWNED, excused cause, persisted separately from [lastGapAt]/[lastGapLabel] so the two never
     * blur: this one names why the call could not have been recorded, the other is the unexplained
     * (daemon-died) case this whole feature exists to catch.
     */
    val lastNotReadyAt: Long = 0L,
    val lastNotReadyLabel: String? = null,
    val lastNotReadyPrerequisite: Prerequisite? = null,
    val sweepWatermark: Long = 0L,
    val observedCallEnds: List<Long> = emptyList(),
    /**
     * Epoch millis at the start of the span this install has, as far as it knows, been
     * CONTINUOUSLY able to record in — or 0 if never established. Not monotonic: a confirmed
     * not-ready observation restarts it forward, since that observation is positive evidence the
     * earlier span is no longer vouched for. See [SetupHealthStore.observationWindowStart].
     */
    val observationWindowStart: Long = 0L
)

/**
 * Persists what real calls proved. Its own preference file rather than more keys on AppPreferences,
 * which is already oversized (see the agreed split in docs/dev-notes/backlog.md).
 *
 * [observeCall] records that a call was seen AT ALL, whatever the outcome — it answers the sweep's
 * "did we observe this call", never "did it work". A call that failed loudly is still one the sweep
 * must not report as unseen.
 */
class SetupHealthStore(context: Context) {

    private val appContext = context.applicationContext

    private val prefs = appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    fun read(): HealthFacts = HealthFacts(
        lastVerifiedAt = prefs.getLong(KEY_VERIFIED_AT, 0L),
        lastRecordedAt = prefs.getLong(KEY_RECORDED_AT, 0L),
        unmeasuredStreak = prefs.getInt(KEY_UNMEASURED_STREAK, 0),
        lastRecordedGapSeconds = prefs.getInt(KEY_RECORDED_GAP_S, 0),
        lastRecordedGapUnchecked = prefs.getBoolean(KEY_RECORDED_GAP_UNCHECKED, false),
        verifiedFingerprint = prefs.getString(KEY_VERIFIED_FINGERPRINT, null),
        lastFailureAt = prefs.getLong(KEY_FAILURE_AT, 0L),
        lastFailureReason = prefs.getString(KEY_FAILURE_REASON, null)?.let { name ->
            FailureReason.entries.firstOrNull { it.name == name }
        },
        lastFailureLabel = prefs.getString(KEY_FAILURE_LABEL, null),
        lastFailureCallAt = prefs.getLong(KEY_FAILURE_CALL_AT, 0L),
        lastFailureSavedMillis = prefs.getLong(KEY_FAILURE_SAVED_MS, 0L),
        lastGapAt = prefs.getLong(KEY_GAP_AT, 0L),
        lastGapLabel = prefs.getString(KEY_GAP_LABEL, null),
        lastNotReadyAt = prefs.getLong(KEY_NOTREADY_AT, 0L),
        lastNotReadyLabel = prefs.getString(KEY_NOTREADY_LABEL, null),
        lastNotReadyPrerequisite = prefs.getString(KEY_NOTREADY_PREREQUISITE, null)?.let { name ->
            Prerequisite.entries.firstOrNull { it.name == name }
        },
        sweepWatermark = prefs.getLong(KEY_SWEEP_WATERMARK, 0L),
        observedCallEnds = readRing(),
        observationWindowStart = prefs.getLong(KEY_WINDOW_START, 0L)
    )

    /**
     * A call produced a usable recording: the setup is proven as of [atMillis], clearing any failure
     * AND any gap — a later call proving things work again is exactly what retires either warning.
     */
    /**
     * A call whose file was finished and of real size but could not be checked (BabApps #432): it was RECORDED, which is more than
     * "your next call will confirm it", and enough to answer a missed-call warning. Not a verification, so it clears no failure.
     */
    fun recordRecorded(atMillis: Long, unmeasurable: Boolean, gapSeconds: Int = 0, gapUnchecked: Boolean = false) = prefs.edit {
        putLong(KEY_RECORDED_AT, atMillis)
        // The call's takeover gap, for the card (r3 H3); every later recorded call says its own, so a call without one clears it.
        if (gapSeconds > 0) { putInt(KEY_RECORDED_GAP_S, gapSeconds); putBoolean(KEY_RECORDED_GAP_UNCHECKED, gapUnchecked) } else { remove(KEY_RECORDED_GAP_S); remove(KEY_RECORDED_GAP_UNCHECKED) }
        // How many calls in a row went through a path that cannot be measured at all: only then is the card about the PHONE.
        putInt(KEY_UNMEASURED_STREAK, if (unmeasurable) prefs.getInt(KEY_UNMEASURED_STREAK, 0) + 1 else 0)
        // A recorded call answers a missed-call warning. It does NOT answer a failure: only a call that was checked and verified does.
        remove(KEY_GAP_AT); remove(KEY_GAP_LABEL)
        remove(KEY_NOTREADY_AT); remove(KEY_NOTREADY_LABEL); remove(KEY_NOTREADY_PREREQUISITE)
    }

    /**
     * The shape of a finished carrier VOICE_CALL recording on this phone (G02-D2, design §3.5a): the reference a call's continuation is
     * held to when its own first part is too short to tell. One `apply()`, from the service's finish path; never UNKNOWN.
     */
    fun recordCaptureShape(value: com.baba.callvault.services.recording.handoff.StoredShape) = prefs.edit {
        putString(com.baba.callvault.services.recording.handoff.StoredShape.KEY, value.encode())
    }

    /** The last stored shape, or null when none is stored or it does not parse. */
    fun captureShape(): com.baba.callvault.services.recording.handoff.StoredShape? =
        com.baba.callvault.services.recording.handoff.StoredShape.parse(prefs.getString(com.baba.callvault.services.recording.handoff.StoredShape.KEY, null))

    fun recordVerified(atMillis: Long, fingerprint: String) = prefs.edit {
        putLong(KEY_VERIFIED_AT, atMillis)
        putInt(KEY_UNMEASURED_STREAK, 0)
        putString(KEY_VERIFIED_FINGERPRINT, fingerprint)
        remove(KEY_FAILURE_AT); remove(KEY_FAILURE_REASON); remove(KEY_FAILURE_LABEL); remove(KEY_FAILURE_CALL_AT); remove(KEY_FAILURE_SAVED_MS)
        remove(KEY_GAP_AT); remove(KEY_GAP_LABEL)
        remove(KEY_NOTREADY_AT); remove(KEY_NOTREADY_LABEL); remove(KEY_NOTREADY_PREREQUISITE)
    }

    /** A call was handled but produced nothing usable. The last verification date is left intact. [callAt] is the call's start, when known. */
    fun recordFailure(atMillis: Long, reason: FailureReason, label: String?, callAt: Long? = null) = prefs.edit {
        putLong(KEY_FAILURE_AT, atMillis)
        putString(KEY_FAILURE_REASON, reason.name)
        putString(KEY_FAILURE_LABEL, label)
        if (callAt != null && callAt > 0L) putLong(KEY_FAILURE_CALL_AT, callAt) else remove(KEY_FAILURE_CALL_AT)
        remove(KEY_FAILURE_SAVED_MS)
    }

    /**
     * A call cut off by the phone closing CallVault, whose recorded part has now been saved (backlog #4).
     *
     * The call was never observed — the app was dead when it ended — so the sweep reports it as "not
     * recorded". That is no longer true: part of it is. So the call is marked observed (the sweep will not
     * raise it again), its own not-recorded warning is cleared (matched on the call-log start the sweep
     * stored), and the card says it was cut off instead. Any other call's warning is left alone.
     */
    fun recordCutOff(
        atMillis: Long,
        callStartedAt: Long?,
        callEndedAt: Long?,
        label: String?,
        callAt: Long? = null,
        crashed: Boolean = false,
        savedMillis: Long = 0L,
    ) {
        if (callEndedAt != null) observeCall(callEndedAt)
        // commit(), not apply(): the facts of a cut-off call must survive the process dying right after (the worker is off the main thread).
        prefs.edit(commit = true) {
            if (callStartedAt != null && prefs.getLong(KEY_GAP_AT, 0L) == callStartedAt) {
                remove(KEY_GAP_AT); remove(KEY_GAP_LABEL)
            }
            putLong(KEY_FAILURE_AT, atMillis)
            putString(KEY_FAILURE_REASON, (if (crashed) FailureReason.CUT_OFF_CRASH else FailureReason.CUT_OFF).name)
            putString(KEY_FAILURE_LABEL, label)
            if (callAt != null && callAt > 0L) putLong(KEY_FAILURE_CALL_AT, callAt) else remove(KEY_FAILURE_CALL_AT)
            putLong(KEY_FAILURE_SAVED_MS, savedMillis)
        }
    }

    /**
     * A call whose app process died mid-call but whose recorder kept going, saved in full (rescue of a stopped
     * orphan). Unlike [recordCutOff] nothing was lost: the call is marked observed and its own not-recorded warning
     * is cleared; no cut-off failure is claimed.
     */
    fun recordSavedInFull(callStartedAt: Long?, callEndedAt: Long?) {
        if (callEndedAt != null) observeCall(callEndedAt)
        prefs.edit {
            if (callStartedAt != null && prefs.getLong(KEY_GAP_AT, 0L) == callStartedAt) {
                remove(KEY_GAP_AT); remove(KEY_GAP_LABEL)
            }
            // The card says "your LAST call failed": a newer, complete call replaces that line, like a verified call does.
            // Only when this call ended after the stored failure; an unknown end cannot be ordered, so it clears nothing.
            if (callEndedAt != null && callEndedAt > prefs.getLong(KEY_FAILURE_AT, 0L)) {
                remove(KEY_FAILURE_AT); remove(KEY_FAILURE_REASON); remove(KEY_FAILURE_LABEL); remove(KEY_FAILURE_CALL_AT); remove(KEY_FAILURE_SAVED_MS)
            }
        }
    }

    /** Calls [listener] when the card's facts change; see [CARD_KEYS]. Keep the returned listener to remove it. */
    fun registerCardListener(listener: () -> Unit): android.content.SharedPreferences.OnSharedPreferenceChangeListener {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key in CARD_KEYS) listener() }
        prefs.registerOnSharedPreferenceChangeListener(l)
        return l
    }

    fun unregisterCardListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    /**
     * Persists that a call CallVault never observed happened at [atMillis], surviving past the sweep
     * pass that found it. Without this, the gap lived only in that pass's transient result: the sweep's
     * own watermark advance would put the same entry below the watermark on the very next resume, so it
     * would never be found again and the warning would silently vanish. This is the only way the gap
     * outlives the sweep — it clears solely via [recordVerified].
     */
    fun recordGap(atMillis: Long, label: String?) = prefs.edit {
        putLong(KEY_GAP_AT, atMillis)
        putString(KEY_GAP_LABEL, label)
    }

    /**
     * A call the user expected recorded started at [atMillis] while [prerequisite] was missing — a
     * USER-OWNED, excused gap. Persisted under its OWN keys, never [KEY_GAP_AT]/[KEY_GAP_LABEL]: the
     * two must never blur into each other, since one excuses the call and the other is precisely the
     * silent daemon failure this feature exists to report. Cleared only by [recordVerified], exactly
     * like every other warning here — a later call proving things work again is what retires it.
     */
    fun recordMissedWhileNotReady(atMillis: Long, label: String?, prerequisite: Prerequisite) = prefs.edit {
        putLong(KEY_NOTREADY_AT, atMillis)
        putString(KEY_NOTREADY_LABEL, label)
        putString(KEY_NOTREADY_PREREQUISITE, prerequisite.name)
    }

    /**
     * Remembers that a call ended at [endedAtMillis], whatever came of it. Keeps the newest [RING_SIZE].
     * Synchronized: this reads the current ring before writing it back, and two concurrent callers
     * racing here could drop an entry — which reads as a false CallNotRecorded alarm rather than a
     * merely-missed one, exactly what this feature must never do.
     */
    fun observeCall(endedAtMillis: Long) = synchronized(LOCK) {
        val ends = (listOf(endedAtMillis) + readRing()).distinct().sortedDescending().take(RING_SIZE)
        prefs.edit { putString(KEY_OBSERVED_ENDS, ends.joinToString(",")) }
        keepClockReading()
    }

    /**
     * A call end is one of the paired clock readings the gap sweep measures steps from (G12-A2, design W3-G12 §3.2). Taken now, written
     * on the history lane (never on this thread, which may be Main; never dropped). A failure leaves the readings as they were: the
     * sweep's measured interval is then longer, never wrong.
     */
    private fun keepClockReading() {
        val wall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val cachedBoot = com.baba.callvault.system.storage.repair.CaptureClock.cachedBootCount()
        HistoryWrites.post(appContext) {
            val boot = cachedBoot ?: com.baba.callvault.system.storage.repair.CaptureClock.bootCount(appContext)
            ExpectationHistory(prefs).addReading(ClockReading(wall, elapsed, boot, ReadingKind.CALL_END))
        }
    }

    fun setSweepWatermark(millis: Long) = prefs.edit { putLong(KEY_SWEEP_WATERMARK, millis) }

    /**
     * Returns the start of the span this install has, as far as it knows, been CONTINUOUSLY able
     * to record in — establishing or restarting it as needed:
     *  - not ready → stores and returns [nowMillis]. Observing not-ready is positive evidence that
     *    the span up to now is no longer covered, so the window restarts here. This deliberately
     *    means the value is NOT monotonic and CAN move backward-in-meaning (forward in time) even
     *    once set — unlike a simple "first ever ready" timestamp.
     *  - ready and nothing stored yet → stores and returns [nowMillis] (first-ever-ready).
     *  - ready and a value is already stored → returns it unchanged. This is what keeps the case the
     *    whole gap-detection fix exists for working: a user whose status is READY but whose daemon
     *    died at call time still has an OLD window start, so that unrecorded call stays caught.
     *
     * Synchronized for the same reason as [observeCall]: this is a read-then-maybe-write, and two
     * racing callers could otherwise commit two different window starts.
     */
    fun observationWindowStart(isReady: Boolean, nowMillis: Long): Long = synchronized(LOCK) {
        if (!isReady) {
            prefs.edit { putLong(KEY_WINDOW_START, nowMillis) }
            return@synchronized nowMillis
        }
        val existing = prefs.getLong(KEY_WINDOW_START, 0L)
        if (existing != 0L) return@synchronized existing
        prefs.edit { putLong(KEY_WINDOW_START, nowMillis) }
        nowMillis
    }

    private fun readRing(): List<Long> =
        prefs.getString(KEY_OBSERVED_ENDS, null)
            ?.split(',')
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?.sortedDescending()
            .orEmpty()

    companion object {
        /**
         * One lock for every instance: the facts live in one shared preferences file but the store is built
         * wherever it is needed, so an instance lock (the old `@Synchronized`) excluded nothing (review C139).
         */
        internal val LOCK = Any()

        /**
         * How many of the newest observed call ends [observeCall] keeps; the sweep's eviction
         * horizon. Public so callers of [CallGapDetector.sweep] can pass it as `ringCapacity`.
         */
        const val RING_SIZE = 20

        private const val FILE_NAME = "cv_setup_health"
        private const val KEY_VERIFIED_AT = "last_verified_at"
        private const val KEY_RECORDED_AT = "last_recorded_at"
        private const val KEY_UNMEASURED_STREAK = "unmeasured_streak"
        private const val KEY_RECORDED_GAP_S = "last_recorded_gap_s"
        private const val KEY_RECORDED_GAP_UNCHECKED = "last_recorded_gap_unchecked"
        private const val KEY_VERIFIED_FINGERPRINT = "verified_fingerprint"
        private const val KEY_FAILURE_AT = "last_failure_at"
        private const val KEY_FAILURE_REASON = "last_failure_reason"
        private const val KEY_FAILURE_LABEL = "last_failure_label"
        private const val KEY_FAILURE_CALL_AT = "last_failure_call_at"
        private const val KEY_FAILURE_SAVED_MS = "last_failure_saved_ms"
        private const val KEY_GAP_AT = "last_gap_at"
        private const val KEY_GAP_LABEL = "last_gap_label"
        private const val KEY_NOTREADY_AT = "last_notready_at"
        private const val KEY_NOTREADY_LABEL = "last_notready_label"
        private const val KEY_NOTREADY_PREREQUISITE = "last_notready_prerequisite"
        private const val KEY_SWEEP_WATERMARK = "sweep_watermark"
        private const val KEY_OBSERVED_ENDS = "observed_call_ends"

        /** The keys whose change alters what the card says (not the sweep's bookkeeping). */
        private val CARD_KEYS = setOf(KEY_VERIFIED_AT, KEY_RECORDED_AT, KEY_FAILURE_AT, KEY_FAILURE_REASON, KEY_GAP_AT, KEY_NOTREADY_AT)
        private const val KEY_WINDOW_START = "observation_window_start"
    }
}

/** Any call that was recorded and finished, measured or not: what the missed-call warnings are armed by. */
val HealthFacts.everRecorded: Boolean get() = lastVerifiedAt > 0L || lastRecordedAt > 0L
