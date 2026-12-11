/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines

/**
 * How an app call's recording ended, as one always-on line (review N8).
 *
 * A vivo phone (Android 17, China firmware) started 23 app-call recordings and saved none; the always-on log had
 * each "capture path: VoIP" start and nothing after it, because every discard path wrote only to the debug log,
 * which was off. [VoipRecordingCoordinator] now writes exactly one of these for every app call it acts on, through
 * [com.baba.callvault.system.diagnostics.CallEndLog]. No names and no numbers: the reason, the recorded length and
 * the file size only.
 */
object VoipOutcome {

    enum class Kind(val word: String) {
        SAVED("SAVED"), DISCARDED("DISCARDED"), FAILED("FAILED"), NOT_STARTED("NOT STARTED"),

        /** Recorded and kept in CallVault's own storage, to be saved into a folder later (review N5). */
        WAITING("WAITING"),
    }

    enum class Reason(val kind: Kind, val why: String, val template: DecisionLines) {
        SAVED(Kind.SAVED, "published to the recordings folder", DecisionLines.VOIP_OUTCOME_SAVED),
        SAVED_UNCHECKED(Kind.SAVED, "published to the recordings folder, but the after-call steps failed before the library entry", DecisionLines.VOIP_OUTCOME_SAVED_UNCHECKED),

        // Not started: nothing was recorded.
        MASTER_SWITCH_OFF(Kind.NOT_STARTED, "the master recording switch is off", DecisionLines.VOIP_OUTCOME_MASTER_SWITCH_OFF),
        /** G12-A1 (design §2.3): app-call recording is switched off, at the detector or the coordinator. */
        VOIP_SWITCHED_OFF(Kind.NOT_STARTED, "app-call recording is switched off", DecisionLines.VOIP_OUTCOME_VOIP_SWITCHED_OFF),
        RECORDER_NOT_CONNECTED(Kind.NOT_STARTED, "the recorder host is not connected", DecisionLines.VOIP_OUTCOME_RECORDER_NOT_CONNECTED),
        APP_SWITCHED_OFF(Kind.NOT_STARTED, "this app is switched off for recording", DecisionLines.VOIP_OUTCOME_APP_SWITCHED_OFF),
        CALLER_IGNORED(Kind.NOT_STARTED, "the caller is on the ignore list", DecisionLines.VOIP_OUTCOME_CALLER_IGNORED),
        NO_FOLDER(Kind.NOT_STARTED, "the recordings folder is missing or not writable", DecisionLines.VOIP_OUTCOME_NO_FOLDER),
        FILE_NOT_CREATED(Kind.NOT_STARTED, "the output file could not be created", DecisionLines.VOIP_OUTCOME_FILE_NOT_CREATED),
        RECORDER_REFUSED(Kind.NOT_STARTED, "the recorder refused the app-call capture", DecisionLines.VOIP_OUTCOME_RECORDER_REFUSED),
        ENDED_DURING_START_CHECK(Kind.NOT_STARTED, "the call ended while its start waited for the leftover-session check", DecisionLines.VOIP_OUTCOME_ENDED_DURING_START_CHECK),
        STARTED_TOO_LATE(Kind.NOT_STARTED, "the call's audio began before the capture policy was armed, so only one side could be captured; refused, nothing recorded (G03 §5.1)", DecisionLines.VOIP_OUTCOME_STARTED_TOO_LATE),
        /** BabApps #561: the start never reached the recorder (a binder failure), as opposed to a recorder that said no. */
        START_TRANSPORT_FAILED(Kind.NOT_STARTED, "the start did not reach the recorder (a binder failure while it was alive); not recorded", DecisionLines.VOIP_OUTCOME_START_TRANSPORT_FAILED),
        START_FAILED(Kind.NOT_STARTED, "a start step threw (see the step line before this one); not recorded", DecisionLines.VOIP_OUTCOME_START_FAILED),
        ENDED_BEFORE_START(Kind.NOT_STARTED, "the call ended while its start was being decided (identity read off the main thread)", DecisionLines.VOIP_OUTCOME_ENDED_BEFORE_START),

        // Started, then deliberately not kept.
        IGNORED_AT_START(Kind.DISCARDED, "the caller, read right after the capture opened, is on the ignore list", DecisionLines.VOIP_OUTCOME_IGNORED_AT_START),
        IGNORED_LATE(Kind.DISCARDED, "the caller, found during the call, is on the ignore list", DecisionLines.VOIP_OUTCOME_IGNORED_LATE),
        APP_SWITCHED_OFF_LATE(Kind.DISCARDED, "the app, found during the call, is switched off for recording", DecisionLines.VOIP_OUTCOME_APP_SWITCHED_OFF_LATE),
        NEVER_CONNECTED(Kind.DISCARDED, "the call never connected (ring-time mode dip, no call-voice player)", DecisionLines.VOIP_OUTCOME_NEVER_CONNECTED),
        ENDED_BEFORE_CAPTURE(Kind.DISCARDED, "the call ended before the capture got going (under 3 s, far side never heard)", DecisionLines.VOIP_OUTCOME_ENDED_BEFORE_CAPTURE),
        UNANSWERED(Kind.DISCARDED, "\"Start when they answer\": the call ended while still held for the answer", DecisionLines.VOIP_OUTCOME_UNANSWERED),
        TOO_SHORT(Kind.DISCARDED, "under the minimum duration setting", DecisionLines.VOIP_OUTCOME_TOO_SHORT),

        // Started, and lost or left behind by a fault.
        NO_AUDIO(Kind.FAILED, "the capture wrote no audio (it never started in the recorder)", DecisionLines.VOIP_OUTCOME_NO_AUDIO),
        STAGING_MISSING(Kind.FAILED, "the staged recording's details are missing; nothing to publish", DecisionLines.VOIP_OUTCOME_STAGING_MISSING),
        NOT_PUBLISHED(Kind.FAILED, "could not publish to the recordings folder; kept in staging for the rescue", DecisionLines.VOIP_OUTCOME_NOT_PUBLISHED),
        NOT_STOPPED(Kind.FAILED, "the recorder did not confirm it stopped; left to the orphan check and the rescue", DecisionLines.VOIP_OUTCOME_NOT_STOPPED),

        // Recorded while the recordings folder was not usable (review N5).
        WAITING_FOR_FOLDER(Kind.WAITING, "the recordings folder was not usable; kept in CallVault's own storage until a folder is usable", DecisionLines.VOIP_OUTCOME_WAITING_FOR_FOLDER),
    }

    /**
     * BabApps #561: the outcome of an app-call start that did not start. A binder failure ([android.os.RemoteException], e.g.
     * "Transaction failed on small parcel") never reached the recorder, so it is not "the recorder refused"; a plain false or a trust
     * refusal (SecurityException) is.
     */
    fun failedStartReason(error: Throwable?): Reason =
        if (error is android.os.RemoteException) Reason.START_TRANSPORT_FAILED else Reason.RECORDER_REFUSED

    /**
     * The always-on line. [recordedMs] and [sizeBytes] are null when unknown, never guessed. Both carry their unit:
     * the report's redaction hides a bare run of seven or more digits as a phone number.
     */
    fun line(reason: Reason, recordedMs: Long?, sizeBytes: Long?, app: String? = null): String =
        safeLine(reason, recordedMs, sizeBytes, app).render()

    /**
     * [line] as a [SafeLine] (#484 R2): one template per reason (the kind word, the reason name and its why are in the template, so
     * the line keeps its bytes), then the recorded time and the size with their units (a bare long number would read as a phone
     * number to the report's redactor), and, for the reasons in [NAMES_APP], the calling app through [Arg.pkg].
     */
    fun safeLine(reason: Reason, recordedMs: Long?, sizeBytes: Long?, app: String? = null): SafeLine {
        val recorded = recordedMs?.let { SafeLine.of(DecisionLines.VOIP_VALUE_MS, Arg.ms(it)) } ?: SafeLine.of(DecisionLines.VOIP_VALUE_UNKNOWN)
        val size = sizeBytes?.let { SafeLine.of(DecisionLines.VOIP_VALUE_BYTES, Arg.bytes(it)) } ?: SafeLine.of(DecisionLines.VOIP_VALUE_UNKNOWN)
        // #561: its own call site, so the long-number scan sees both positions are typed lines (never a bare number).
        if (reason == Reason.START_TRANSPORT_FAILED) return SafeLine.of(DecisionLines.VOIP_OUTCOME_START_TRANSPORT_FAILED, Arg.line(recorded), Arg.line(size))
        if (reason !in NAMES_APP) return SafeLine.of(reason.template, Arg.line(recorded), Arg.line(size))
        val named = app?.let { Arg.pkg(it) } ?: Arg.line(SafeLine.of(DecisionLines.VOIP_VALUE_UNKNOWN))
        return SafeLine.of(reason.template, Arg.line(recorded), Arg.line(size), named)
    }

    /**
     * The outcomes that name the app's package (G03-A, BabApps #433 comment 1): "Teams vs Devyce" must be readable without
     * debug logging (#450). A package name is not personal data; never a caller.
     */
    private val NAMES_APP = setOf(
        Reason.APP_SWITCHED_OFF, Reason.APP_SWITCHED_OFF_LATE, Reason.CALLER_IGNORED, Reason.IGNORED_AT_START,
        Reason.SAVED, Reason.SAVED_UNCHECKED, Reason.STARTED_TOO_LATE,
    )
}
