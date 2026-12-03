/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.provider.Settings
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.SetupLines

/** What the user answered to "Stay paired for good?". */
enum class KeepPairedAnswer {
    NOT_ASKED, STAY_PAIRED, KEEP_LIMIT,

    /** The dialog's "Stay paired" could not be applied; terminal, so the question never comes back. */
    WRITE_REFUSED,
}

/** The global setting `adb_allowed_connection_time`, behind a seam so the logic can be tested. */
interface AdbConnectionLimit {
    /** The limit in milliseconds, or null when it cannot be read (logged by the implementation). */
    fun read(): Long?

    /** Writes the limit; false when Android refused (logged by the implementation). */
    fun write(ms: Long): Boolean

    /** A call is in progress: nothing may be written now, and that is not a refusal to remember (BabApps #407). */
    fun busy(): Boolean = false
}

/** What CallVault remembers about this feature: the answer, and the value it replaced (null = it never set it). */
interface KeepPairedMemory {
    fun answer(): KeepPairedAnswer
    fun setAnswer(answer: KeepPairedAnswer)
    fun originalMs(): Long?
    fun setOriginalMs(ms: Long?)
}

/**
 * When to ask "Stay paired for good?" — once, in standalone mode, with the pairing in place. Pure: every
 * input is passed in, and every skip has a named reason so the caller can log it.
 */
object KeepPairedPolicy {
    data class Situation(
        val isStandalone: Boolean,
        val isPaired: Boolean,
        val hasSecureSettingsGrant: Boolean,
        val answer: KeepPairedAnswer,
        val isRecordingLive: Boolean,
        /** The current limit, or null when unreadable. */
        val limitMs: Long?,
        /** Off-Wi-Fi recording is on: its loopback connects reset Android's clock, so the pairing does not expire. */
        val isOfflineRecordingOn: Boolean = false,
    )

    enum class Decision(val ask: Boolean) {
        ASK(true),
        SKIP_SHIZUKU_MODE(false),
        SKIP_NOT_PAIRED(false),
        SKIP_NO_GRANT(false),
        SKIP_ALREADY_ANSWERED(false),
        SKIP_RECORDING(false),
        SKIP_UNREADABLE(false),
        SKIP_ALREADY_OFF(false),
        SKIP_OFFLINE_RECORDING(false),
    }

    /** The question asked once more for a user who kept the limit, when the "can't refresh" notice or the mode dialog asked for it (BabApps #496). */
    fun decideAgain(s: Situation, offerPending: Boolean): Decision =
        if (offerPending && s.answer == KeepPairedAnswer.KEEP_LIMIT) decide(s.copy(answer = KeepPairedAnswer.NOT_ASKED)) else Decision.SKIP_ALREADY_ANSWERED

    fun decide(s: Situation): Decision = when {
        !s.isStandalone -> Decision.SKIP_SHIZUKU_MODE
        !s.isPaired -> Decision.SKIP_NOT_PAIRED
        !s.hasSecureSettingsGrant -> Decision.SKIP_NO_GRANT
        s.answer != KeepPairedAnswer.NOT_ASKED -> Decision.SKIP_ALREADY_ANSWERED
        s.isOfflineRecordingOn -> Decision.SKIP_OFFLINE_RECORDING
        s.isRecordingLive -> Decision.SKIP_RECORDING
        s.limitMs == null -> Decision.SKIP_UNREADABLE
        s.limitMs == 0L -> Decision.SKIP_ALREADY_OFF
        else -> Decision.ASK
    }
}

/**
 * Switches Android's 7-day "forget the ADB pairing" limit off (value 0) and back, with the user's consent.
 *
 * Only a value CallVault itself replaced is ever put back: the original is stored when we write, and
 * [restore] does nothing without it (memory rule "only undo switches we set").
 */
object KeepPaired {
    private const val TAG = "CV:KeepPaired"
    const val SETTING = "adb_allowed_connection_time"
    const val ANDROID_DEFAULT_MS = 604_800_000L

    enum class Outcome { DONE, UNREADABLE, WRITE_FAILED, ALREADY_OFF, NOT_OURS, CHANGED_ELSEWHERE, BUSY_CALL }

    /**
     * A limit for the log. Always with its unit: the log redactor hides any bare 7-or-more-digit number as a
     * phone number, and 604800000 is one; "604800000 ms" is left alone (it is a measurement).
     */
    private fun ms(value: Long?): Arg =
        if (value == null) AdbWords.word(AdbLines.WORD_UNREADABLE) else Arg.line(SafeLine.of(AdbLines.KP_MS, limitMs(value)))

    /**
     * A limit in milliseconds (604800000 by default, past [Arg.ms]'s cap of 100 hours): the digits-capped long, always put before a ` ms` in
     * the template, so the redactor keeps it as a measurement.
     */
    private fun limitMs(value: Long): Arg = Arg.bytes(value)

    private val defaultLog: (SafeLine) -> Unit = { AppLogger.i(TAG, it.render()) }

    /**
     * Every outcome of the dialog's "Stay paired" ends in a terminal answer, so the question never reopens:
     * a refusal is [KeepPairedAnswer.WRITE_REFUSED], and the caller tells the user once.
     */
    fun stayPaired(limit: AdbConnectionLimit, memory: KeepPairedMemory, log: (SafeLine) -> Unit = defaultLog): Outcome {
        if (limit.busy()) {
            // Not a refusal: the answer stays as it was, so the question can come back after the call.
            log(SafeLine.of(AdbLines.KP_STAY_BUSY))
            return Outcome.BUSY_CALL
        }
        val before = limit.read()
        if (before == null) {
            log(SafeLine.of(AdbLines.KP_STAY_UNREADABLE))
            memory.setAnswer(KeepPairedAnswer.WRITE_REFUSED)
            return Outcome.UNREADABLE
        }
        if (before == 0L) {
            log(SafeLine.of(AdbLines.KP_STAY_ALREADY))
            memory.setAnswer(KeepPairedAnswer.STAY_PAIRED)
            return Outcome.ALREADY_OFF
        }
        if (!limit.write(0L)) {
            log(SafeLine.of(AdbLines.KP_STAY_REFUSED, limitMs(before)))
            memory.setAnswer(KeepPairedAnswer.WRITE_REFUSED)
            return Outcome.WRITE_FAILED
        }
        val after = limit.read()
        if (after != 0L) {
            log(SafeLine.of(AdbLines.KP_STAY_NOT_TAKEN, ms(after), limitMs(before), limitMs(before)))
            val rolledBack = limit.write(before)
            if (rolledBack) {
                log(SafeLine.of(AdbLines.KP_STAY_ROLLED_BACK, limitMs(before)))
            } else {
                // The setting may really be 0 now; keep the original so the Settings switch can still undo it.
                memory.setOriginalMs(before)
                log(SafeLine.of(AdbLines.KP_STAY_ROLLBACK_FAILED, limitMs(before)))
            }
            memory.setAnswer(KeepPairedAnswer.WRITE_REFUSED)
            return Outcome.WRITE_FAILED
        }
        memory.setOriginalMs(before)
        memory.setAnswer(KeepPairedAnswer.STAY_PAIRED)
        log(SafeLine.of(AdbLines.KP_STAY_DONE, limitMs(before), limitMs(after)))
        return Outcome.DONE
    }

    fun keepLimit(memory: KeepPairedMemory, log: (SafeLine) -> Unit = defaultLog) {
        memory.setAnswer(KeepPairedAnswer.KEEP_LIMIT)
        log(SafeLine.of(AdbLines.KP_KEEP_LIMIT))
    }

    /** Puts the stored original back, but only while the setting still reads 0 as CallVault left it. */
    fun restore(limit: AdbConnectionLimit, memory: KeepPairedMemory, log: (SafeLine) -> Unit = defaultLog): Outcome {
        if (limit.busy()) {
            log(SafeLine.of(AdbLines.KP_RESTORE_BUSY))
            return Outcome.BUSY_CALL
        }
        val original = memory.originalMs()
        if (original == null) {
            log(SafeLine.of(AdbLines.KP_RESTORE_NOT_OURS))
            return Outcome.NOT_OURS
        }
        val before = limit.read()
        if (before == null) {
            log(SafeLine.of(AdbLines.KP_RESTORE_UNREADABLE, limitMs(original)))
            return Outcome.UNREADABLE
        }
        if (before != 0L) {
            memory.setOriginalMs(null)
            memory.setAnswer(KeepPairedAnswer.KEEP_LIMIT)
            log(SafeLine.of(AdbLines.KP_RESTORE_ELSEWHERE, limitMs(before)))
            return Outcome.CHANGED_ELSEWHERE
        }
        if (!limit.write(original)) {
            log(SafeLine.of(AdbLines.KP_RESTORE_REFUSED, limitMs(original)))
            return Outcome.WRITE_FAILED
        }
        memory.setOriginalMs(null)
        memory.setAnswer(KeepPairedAnswer.KEEP_LIMIT)
        log(SafeLine.of(AdbLines.KP_RESTORE_DONE, limitMs(original), ms(limit.read())))
        return Outcome.DONE
    }

    /** True only when the setting provably reads 0; an unreadable setting is never shown as on. */
    fun isOn(limit: AdbConnectionLimit): Boolean = limit.read() == 0L

    /**
     * Whether turning the switch off should ask first: only while the setting still reads 0, i.e. there is a
     * limit to turn back on. Read at tap time; a limit changed elsewhere skips the question, and an unreadable
     * one keeps it (nothing proves it changed).
     */
    fun needsRestoreConfirm(limit: AdbConnectionLimit): Boolean = limit.read().let { it == null || it == 0L }

    /** Whether the switch may be turned off: only when CallVault replaced the value. */
    fun canRestore(memory: KeepPairedMemory): Boolean = memory.originalMs() != null

    /** Logged when the mode switches to Shizuku: the setting stays as it is. */
    fun logLeftAsIs(limit: AdbConnectionLimit, memory: KeepPairedMemory, log: (SafeLine) -> Unit = defaultLog) {
        log(SafeLine.of(AdbLines.KP_LEFT_AS_IS, ms(limit.read()), Arg.flag(canRestore(memory))))
    }

    /** The real setting. Failures are logged here, with the reason, and never thrown. */
    fun systemLimit(context: Context): AdbConnectionLimit = object : AdbConnectionLimit {
        override fun read(): Long? = try {
            Settings.Global.getLong(context.contentResolver, SETTING, ANDROID_DEFAULT_MS)
        } catch (e: Exception) {
            AppLogger.w(TAG, SafeLine.of(SetupLines.KEEP_PAIRED_CANNOT_READ, Arg.failure(e)).render())
            null
        }

        override fun write(ms: Long): Boolean {
            val result = AdbSettingsWriter.write(context, SETTING, ms.toString())
            if (!result.written) AppLogger.w(TAG, "Cannot write $SETTING: ${result.outcome} (${result.trail})")
            return result.written
        }

        override fun busy(): Boolean = runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(context) }.getOrDefault(true)
    }

    fun memory(context: Context): KeepPairedMemory {
        val prefs = AppPreferences(context)
        return object : KeepPairedMemory {
            override fun answer() = prefs.getKeepPairedAnswer()
            override fun setAnswer(answer: KeepPairedAnswer) = prefs.setKeepPairedAnswer(answer)
            override fun originalMs() = prefs.getKeepPairedOriginalMs()
            override fun setOriginalMs(ms: Long?) = prefs.setKeepPairedOriginalMs(ms)
        }
    }

    /** Whether the question is asked once more (BabApps #496): a notice or the mode dialog asked for it, and the user had kept the limit. */
    fun shouldAskAgain(context: Context): Boolean =
        KeepPairedPolicy.decideAgain(situationOf(context), PairingClockStore(context).offerPending()).ask

    /** The offer was shown: it is not shown again for the same request. */
    fun clearOfferRequest(context: Context) = PairingClockStore(context).setOfferPending(false)

    private fun situationOf(context: Context): KeepPairedPolicy.Situation {
        val prefs = AppPreferences(context)
        return KeepPairedPolicy.Situation(
            isStandalone = !prefs.getPrivilegedMode().needsShizuku,
            isPaired = prefs.isAdbPaired(),
            hasSecureSettingsGrant = AdbShell.hasWriteSecureSettings(context),
            answer = prefs.getKeepPairedAnswer(),
            isRecordingLive = isRecordingLive(),
            limitMs = systemLimit(context).read(),
            isOfflineRecordingOn = prefs.isOfflineRecordingEnabled(),
        )
    }

    /** Whether to ask now, and (logged) why not. Cheap enough for Home's resume. */
    fun shouldAsk(context: Context): Boolean {
        val decision = KeepPairedPolicy.decide(situationOf(context))
        // Home re-evaluates on every resume: say why not only when the reason changes.
        if (decision != lastDecision) {
            lastDecision = decision
            if (!decision.ask) AppLogger.d(TAG, "Not asking 'Stay paired for good?': $decision")
        }
        // A kept limit is asked once more when the "can't refresh" notice or the mode dialog asked for it (BabApps #496).
        return (decision.ask && !askedThisProcess) || shouldAskAgain(context)
    }

    @Volatile private var lastDecision: KeepPairedPolicy.Decision? = null

    /** The question was shown (or is waiting) this app start; a dismissal without an answer asks again next start. */
    @Volatile private var askedThisProcess = false

    fun logAsked() {
        askedThisProcess = true
        AppLogger.i(TAG, "Asked 'Stay paired for good?'")
    }

    fun logDismissedWithoutAnswer() =
        AppLogger.i(TAG, "'Stay paired for good?' dismissed without an answer; it is asked again next app start")

    fun logRestoreChoice(confirmed: Boolean) =
        AppLogger.i(TAG, if (confirmed) "Switch off: the user confirmed turning the 7-day limit back on" else "Switch off: the user cancelled")

    /** A call is being recorded: the daemon says so, or a recording owns the shared notification. */
    internal fun isRecordingLive(): Boolean =
        runCatching { RecorderConnection.service?.isRecording == true }.getOrDefault(false) ||
            SharedStatusNotice.isHeldByRecording
}
