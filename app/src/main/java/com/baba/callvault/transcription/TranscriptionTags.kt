/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

/**
 * The tags every transcription request carries besides [TranscriptionScheduler.TAG_RUN] (G10 §3.1).
 *
 * WorkManager never shows a request's inputs or its unique name again, so whatever a later reader needs is written here:
 * - the kind and the recording, for the pill, both Stops and the per-name stale-row release (§3.4);
 * - the inputs, so a kick (§3.9) can build exactly the same request again, `requestSeq` included and never re-read.
 *
 * Work without a kind tag is 2.5.1's (§3.10): it "may be for any name".
 */
internal object TranscriptionTags {

    const val KIND_PREFIX = "cv_transcription_kind:"
    const val NAME_PREFIX = "cv_transcription_name:"
    const val LANG_PREFIX = "cv_tx_lang:"
    const val SERVICE_PREFIX = "cv_tx_service:"
    const val USER = "cv_tx_user:1"
    const val REQSEQ_PREFIX = "cv_tx_reqseq:"

    /** A tap on a call that is only in Drive (G10 §7.5, F2): a kick rebuilds the request with the Drive network rule. */
    const val DRIVE_ONLY = "cv_tx_drive:1"

    /** The explicit UNREAD flag (G10 §2.7, r2 M5): the request site could not read the sequence. Distinct from a real 0. */
    const val REQSEQ_UNREAD = REQSEQ_PREFIX + "unread"

    /** On the sweep's one-time retry only: like the nightly sweep it holds stale rows back only while it RUNS (§3.4). */
    const val SWEEP_RETRY = "cv_transcription_sweep_retry"

    enum class Kind(val value: String) {
        TAP("tap"), AFTER_CALL("after_call"), SWEEP("sweep");

        val tag: String get() = KIND_PREFIX + value
    }

    /** What one request was asked with, as its tags say. */
    data class Request(
        val kind: Kind?,
        val name: String?,
        val language: String? = null,
        val service: String? = null,
        val userRequested: Boolean = false,
        val requestSeq: Long? = null,
        val requestSeqUnread: Boolean = false,
        val driveOnly: Boolean = false,
    ) {
        /** 2.5.1 work, or anything else without a kind: it cannot be told apart or rebuilt (§3.10). */
        val isTagged: Boolean get() = kind != null
    }

    fun tagsFor(request: Request): Set<String> = buildSet {
        request.kind?.let { add(it.tag) }
        request.name?.let { add(NAME_PREFIX + it) }
        request.language?.let { add(LANG_PREFIX + it) }
        request.service?.let { add(SERVICE_PREFIX + it) }
        if (request.userRequested) add(USER)
        if (request.driveOnly) add(DRIVE_ONLY)
        if (request.requestSeqUnread) add(REQSEQ_UNREAD) else request.requestSeq?.let { add(REQSEQ_PREFIX + it) }
    }

    fun parse(tags: Set<String>): Request {
        fun valueOf(prefix: String): String? = tags.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
        return Request(
            kind = valueOf(KIND_PREFIX)?.let { v -> Kind.entries.firstOrNull { it.value == v } },
            name = valueOf(NAME_PREFIX),
            language = valueOf(LANG_PREFIX),
            service = valueOf(SERVICE_PREFIX),
            userRequested = USER in tags,
            requestSeq = tags.firstNotNullOfOrNull { if (it.startsWith(REQSEQ_PREFIX)) it.removePrefix(REQSEQ_PREFIX).toLongOrNull() else null },
            requestSeqUnread = REQSEQ_UNREAD in tags,
            driveOnly = DRIVE_ONLY in tags,
        )
    }
}
