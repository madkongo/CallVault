/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.BuildConfig

/**
 * Debug-only fault hooks for the finish path (BabApps #432 §0, checklist 9): the real code path, made to fail on purpose,
 * so the emulator runs can prove what a slow or broken encoder does to a call.
 *
 * Read from the system property `debug.cv.fault` (`adb shell setprop debug.cv.fault enc_slow_eos=8000,drain_abandon`), in
 * both the recorder (shell uid) and the app. A release build reads nothing: [current] returns [NONE] without touching the
 * property when [BuildConfig.DEBUG] is false, and R8 drops the rest.
 *
 * - enc_open_throw: the handoff encoder's open throws (the call must record direct instead).
 * - enc_slow_eos=<ms>: the encoder waits this long before its EOS (the direct finish then reads UNFINALISED, then late).
 * - enc_feed_stall=<ms>: the encoder input stalls this long once.
 * - drain_abandon: the handoff stop abandons the native final flush at once.
 * - attr_a12_fallback: reserved for G02-D (§5).
 * - voip_mode_owner=<uid>, voip_capture_none, voip_capture_unread, voip_capture_extra=<uid>:<src> (G03-A §0): what the
 *   recorder's call-identity read reports for the mode owner and the live captures (VoipCallCandidates).
 * - voip_callapp_capture=absent|live_vc|live_mic|silenced|unread, voip_own_silenced=null|true|false (G03-D §5.3): what the mic
 *   re-take gate reads for another app's capture and for our own record's silenced flag (VoipCaptureSession).
 * - g16_crash_after_rename, g16_staging_age_ms=<ms>, g16_note_kill_after_truncate: G16-A's publish, leftover and note hooks.
 * - g16_presence=gone|present|unknown|timeout: G16-B's copier presence answer (the copier process reads it).
 * - g16_record_local_fail: G16-C's own-publish ledger: the next own catalog write fails (app side, once per process).
 * - g16_move_proof=verified|different|gone|unknown|unseekable: G16-C's copier move-proof answer (the copier process reads it).
 * - switch_slow_teardown=<ms>, shizuku_bind_never_answers, shizuku_bind_late=<ms> (G05-A §0, app side): hold the mode switch
 *   after its teardown, drop a Shizuku delivery, or handle it late, for the switch device runs 3-5.
 * - backup_scale=<n> (G07-A §11 E3, app side): the keep-alive backup alarm's steps and re-arm interval divided by n
 *   (1..3600, at least 1 s), so the 20 min → 1 h → 3 h → 6 h back-off can be watched on an emulator.
 * - cloud_400_body=<text> (G10-E §5.2, run E7, app side): a cloud 400's body reads as <text> for the refusal classifier
 *   (no commas: the property is a comma list). Nothing is sent that would not be sent anyway.
 * - tx_pass_fail_after=<n> (G10-E/C, run E6, app side): cloud passes with a 0-based index of n or more fail as a passing
 *   cloud failure (RETRY_LATER, after PassRetry's tries) without being sent. Clear it to let the retry through.
 * - tx_call_up=true|false|unread, tx_thermal=<int>, tx_saver=on|off|unread (G10-C §0, runs E4/E5, app side): what the
 *   transcription yield reads for the call signals, the thermal status and Battery Saver (`on` also reads "no charger", so
 *   the SAVER row can be driven on a plugged-in emulator). State machine only; D12 runs the real platform paths.
 * - binder_path2 (G13-A PIN-3, recorder side): the provider delivery uses only its second path (the system context).
 * - connect_settle_ms=<ms> (G06-C D1, app side): the pause after a new ADB connection is this many ms instead of 2500, to
 *   measure shorter ones. The shipped value is not changed by it (ConnectSettle).
 * - direct_start_throw (G13-D1, PIN-2, recorder side): DirectAudioRecorderSession.start() refuses before any AudioRecord is made
 *   (IllegalStateException, fixed message), so the recorder takes its scrcpy fallback; the only way to force that route on a
 *   phone whose direct path works (the root host's /data/local/cv-scrcpy/ run).
 * - grant_blocked (G06-C, app side): the self-grant sees the OEM property as BLOCKED, so the skip can be watched on a phone
 *   that does not block the shell.
 */
object DebugFaults {
    /** [textValued]: the value is text (`key=<text>`), not a number of ms. */
    enum class Fault(val key: String, val textValued: Boolean = false) {
        ENC_OPEN_THROW("enc_open_throw"),
        ENC_SLOW_EOS("enc_slow_eos"),
        ENC_FEED_STALL("enc_feed_stall"),
        DRAIN_ABANDON("drain_abandon"),
        ATTR_A12_FALLBACK("attr_a12_fallback"),
        ENC_OPEN_STALL("enc_open_stall"),
        VOIP_MODE_OWNER("voip_mode_owner"),
        VOIP_CAPTURE_NONE("voip_capture_none"),
        VOIP_CAPTURE_UNREAD("voip_capture_unread"),
        VOIP_CAPTURE_EXTRA("voip_capture_extra", textValued = true),

        /** G03-D §5.3 (run D10): what the re-take gate reads for the call app's capture: absent, live_vc, live_mic, silenced or unread. */
        VOIP_CALLAPP_CAPTURE("voip_callapp_capture", textValued = true),

        /** G03-D §5.3 (run D10): what Android says of OUR near record's silenced flag: null, true or false. */
        VOIP_OWN_SILENCED("voip_own_silenced", textValued = true),

        /** G16 §0: a crash right after the publish's rename, before the caller has the URI (device run 4). */
        G16_CRASH_AFTER_RENAME("g16_crash_after_rename"),

        /** G16 §0: the leftover sweep's 24 h, in ms, for device run 4. */
        G16_STAGING_AGE_MS("g16_staging_age_ms"),

        /** G16 §0: a note update is abandoned after its read, as a kill inside the write would (the old note must stay). */
        G16_NOTE_KILL_AFTER_TRUNCATE("g16_note_kill_after_truncate"),

        /** G16 §0 (G16-B): the copier's presence answer, `gone`, `present`, `unknown` or `timeout` (holds past the app's 15 s limit). */
        G16_PRESENCE("g16_presence", textValued = true),

        /** G16 §0 (G16-C): the next own catalog write (`recordLocal` by a CallVault writer) fails, once per process (ledger test). */
        G16_RECORD_LOCAL_FAIL("g16_record_local_fail"),

        /** G16 §0 (G16-C): the copier's move-proof answer, `verified`, `different`, `gone`, `unknown` or `unseekable`. */
        G16_MOVE_PROOF("g16_move_proof", textValued = true),

        /** G07-A §11 E3: the backup alarm's delays divided by n (app side, debug builds only). */
        BACKUP_SCALE("backup_scale"),

        /** G06-A (E1): the launcher's daemon scan read parks until its bound gives up on it. App side. */
        BRINGUP_PARK_SCAN("bringup_park_scan"),

        /** G05-A §0: the switch holds this many ms between its teardown and its bring-up (rotation and call-start runs). App side. */
        SWITCH_SLOW_TEARDOWN("switch_slow_teardown"),

        /** G05-A §0: a Shizuku bind is asked for, but its delivery is dropped, as if the host never answered. App side. */
        SHIZUKU_BIND_NEVER_ANSWERS("shizuku_bind_never_answers"),

        /** G05-A §0: a Shizuku delivery is handled this many ms late (the late-delivery run). App side. */
        SHIZUKU_BIND_LATE("shizuku_bind_late"),

        /** G10 §0: every bounded transcription WorkManager read answers UNREAD (G10-B's keep-everything rows). App side. */
        TX_WM_UNREAD("tx_wm_unread"),

        /** G10 §0: the recordings catalog read of the transcription queue answers UNREAD (rename resolve, kick probe). App side. */
        TX_CATALOG_UNREAD("tx_catalog_unread"),
        /** G06-B §0: the carrier wait's call-state read, `offhook`, `idle`, `ringing` or `unread` (runs E3, D5). App side. */
        CARRIER_CALL_STATE("carrier_call_state", textValued = true),

        /** G06-B §0: a standalone bring-up returns without a binder, as if the recorder never came (run E3). App side. */
        BRINGUP_NO_BINDER("bringup_no_binder"),

        /** G06-B §0: the leader of a bring-up holds this many ms before launching (run E2). App side. */
        BRINGUP_SLOW_LEADER("bringup_slow_leader"),

        /** G06-B §0: the held recorder binder reads dead at the launcher's reuse check (run D2, sweep M2). App side. */
        BRINGUP_DEAD_REUSE("bringup_dead_reuse"),

        /** G06-B §0: the host is dropped right before a capture path's start, after its bring-up (run E4). App side. */
        BRINGUP_HOST_DIES_AT_START("bringup_host_dies_at_start"),

        /** G06-B §0: the launcher stamps no progress for this many ms (run E5). App side. */
        BRINGUP_NO_PROGRESS("bringup_no_progress"),

        /** G10-E §5.2 (run E7): a cloud 400's body, as the refusal classifier reads it. App side, debug builds only. */
        CLOUD_400_BODY("cloud_400_body", textValued = true),

        /** G10-E/C (run E6): cloud passes from this 0-based index on fail as a passing failure, unsent. App side, debug only. */
        TX_PASS_FAIL_AFTER("tx_pass_fail_after"),

        /** G10-C (runs E4/E5): the call signals the transcription yield reads, `true`, `false` or `unread`. App side. */
        TX_CALL_UP("tx_call_up", textValued = true),

        /** G10-C (run E5): the thermal status the transcription yield reads (PowerManager.THERMAL_STATUS_*). App side. */
        TX_THERMAL("tx_thermal"),

        /** G10-C (run E5): Battery Saver as the transcription yield reads it, `on` (and no charger), `off` or `unread`. App side. */
        TX_SAVER("tx_saver", textValued = true),

        /**
         * G12-B (device run B3): the system report strips the `-v uid` column from every log line before deciding which are
         * ours, so the tag+process fallback can be seen classifying a recorder line. App side, debug builds only.
         */
        REPORT_STRIP_UID("report_strip_uid"),

        /**
         * G12-A1 (design §8 run A1-5): at a phone call's decision, this many always-on lines (600 when no number) are posted on
         * the main thread at once, to show the writer's full queue and its "lines dropped" line. App side, debug builds only.
         */
        ALWAYS_ON_FLOOD("always_on_flood"),

        /**
         * G13-A (PIN-3, A1): the recorder's provider delivery skips its first path (getContentProviderExternal) and goes
         * straight to the system-context fallback, so the device run proves both paths still reach the guarded provider.
         * Recorder side (shell uid), debug builds only.
         */
        BINDER_PATH2("binder_path2"),

        /** G06-C D1: the pause after a new ADB connection, in ms, instead of the shipped 2500 (measurement only). App side, debug only. */
        CONNECT_SETTLE_MS("connect_settle_ms"),

        /** G06-C: the self-grant reads the OEM property as BLOCKED (the skip run on a phone whose shell is not blocked). App side, debug only. */
        GRANT_BLOCKED("grant_blocked"),

        /** G13-D1 (PIN-2): the direct capture's start throws before any AudioRecord, so the recorder falls back to scrcpy. Recorder side, debug only. */
        DIRECT_START_THROW("direct_start_throw"),

        /**
         * G02-D2 (#400): the recorder releases the delivered handoff record N ms (default 5000) after the FIRST delivery of a call, as a platform
         * invalidation would end it, and refuses the re-arm that follows, so the app's capture ends for good while the call is up (a SOURCE end,
         * which the takeover may take over). Recorder side, debug only.
         */
        HANDOFF_END_FOR_GOOD("handoff_end_for_good"),

        /** G02-D2 (#400): the release proof answers STILL_LISTED whatever the dumps say (UNPROVEN -> today's loud end). Recorder side, debug only. */
        TAKEOVER_PROOF_UNPROVEN("takeover_proof_unproven"),

        /** G02-D2 (#400): the takeover's reader dies with a read error N ms (default 5000) after it starts. Recorder side, debug only. */
        TAKEOVER_FEED_DIES("takeover_feed_dies"),

        /** G02-D2 (#400): the takeover's capture delivers exact zeros instead of what it read (the both-sides gate must refuse it). Recorder side, debug only. */
        TAKEOVER_SILENT("takeover_silent"),

        /**
         * BabApps #569 (runs D2, D3, D7, D8, D10): `direct_read_dead=<afterMs>:<lenMs>:<code>`. The direct capture's FIRST record reads the error `<code>`
         * (default -6, DEAD_OBJECT) from `<afterMs>` after its first read, for `<lenMs>`, as a dead record does. Recorder side, debug only.
         */
        DIRECT_READ_DEAD("direct_read_dead", textValued = true),

        /** BabApps #569 (run D8): `direct_zero_run=<afterMs>:<lenMs>` (up to four windows separated by /). The direct capture's FIRST record reads 0 bytes from `<afterMs>` for `<lenMs>`, as a ring that stopped filling does. Recorder side, debug only. */
        DIRECT_ZERO_RUN("direct_zero_run", textValued = true),

        /** BabApps #569 (run D9): `direct_mode=<afterMs>:<mode>[:<untilMs>]`. From `<afterMs>` after the first mode read (until `<untilMs>` when given, else for good) the direct capture is told this audio mode (-1 = unreadable). Recorder side, debug only. */
        DIRECT_MODE("direct_mode", textValued = true),

        /** BabApps #569 r4: `direct_mode_slow=<afterMs>:<ms>:<untilMs>`. From `<afterMs>` until `<untilMs>` after the first mode read each read of the audio mode takes `<ms>` (an interruptible sleep). Recorder side, debug only. */
        DIRECT_MODE_SLOW("direct_mode_slow", textValued = true),

        /** BabApps #569 (run D3): `direct_reopen_fail=<n>`. The first `<n>` opens of the direct capture's reopen or probe fail. Recorder side, debug only. */
        DIRECT_REOPEN_FAIL("direct_reopen_fail"),

        /**
         * BabApps #533 proof seam: the recorder reads the app's newest exit as reason OTHER with this text (for example
         * `iAwareR[SmartClean] -1ms(fg-service)`), so `am force-stop` on an emulator exercises the phone-kill return. No commas in the text.
         */
        OEM_EXIT_TEXT("oem_exit_text", textValued = true),
    }

    data class Set(val faults: Map<Fault, Long?>, val texts: Map<Fault, String> = emptyMap()) {
        fun has(f: Fault): Boolean = faults.containsKey(f)

        /** The fault's value in ms, 0 when absent or given without one. */
        fun ms(f: Fault): Long = faults[f] ?: 0L

        /** A fault given a text value (`key=<text>`), or null. */
        fun text(f: Fault): String? = texts[f]
    }

    val NONE = Set(emptyMap())

    private const val PROPERTY = "debug.cv.fault"

    /** Test hook: replaces the property read. */
    @Volatile internal var readForTest: (() -> String?)? = null

    /** The faults set now. Read once per capture by its caller, never per chunk. Always [NONE] in a release build. */
    fun current(): Set {
        if (!BuildConfig.DEBUG) return NONE
        val raw = readForTest?.invoke() ?: readProperty()
        return parse(raw, debug = true)
    }

    /** Pure: [prop] is a comma list of `key` or `key=<ms>`; anything unknown or garbled is ignored. */
    fun parse(prop: String?, debug: Boolean): Set {
        if (!debug || prop.isNullOrBlank()) return NONE
        val found = HashMap<Fault, Long?>()
        val texts = HashMap<Fault, String>()
        for (part in prop.split(',')) {
            val kv = part.trim().split('=', limit = 2)
            val fault = Fault.entries.firstOrNull { it.key == kv[0].trim() } ?: continue
            if (kv.size == 2 && fault.textValued) {
                val v = kv[1].trim().takeIf { it.isNotEmpty() } ?: continue
                texts[fault] = v
                found[fault] = null
            } else if (kv.size == 2) {
                val v = kv[1].trim().toLongOrNull() ?: continue
                found[fault] = v.coerceAtLeast(0L)
            } else {
                found[fault] = null
            }
        }
        return Set(found, texts)
    }

    /** `voip_own_silenced=null|true|false` as the flag it forces; [Forced.None] when the hook is not set. */
    internal sealed class OwnSilenced {
        object None : OwnSilenced()
        data class Forced(val value: Boolean?) : OwnSilenced()
    }

    internal fun ownSilenced(set: Set): OwnSilenced = when (set.text(Fault.VOIP_OWN_SILENCED)?.trim()) {
        "true" -> OwnSilenced.Forced(true)
        "false" -> OwnSilenced.Forced(false)
        "null" -> OwnSilenced.Forced(null)
        else -> OwnSilenced.None
    }

    /** The identity hooks, for the recorder's candidates read. */
    internal fun candidateFaults(set: Set): VoipCallCandidates.Faults {
        if (set.faults.isEmpty()) return VoipCallCandidates.NO_FAULTS
        val extra = set.text(Fault.VOIP_CAPTURE_EXTRA)?.split(':')?.takeIf { it.size == 2 }?.let { (uid, src) ->
            val u = uid.trim().toIntOrNull()
            val s = VoipCallCandidates.sourceFromName(src.trim())
            if (u == null || s < 0) null else VoipCallCandidates.RawCap(u, s, null)
        }
        return VoipCallCandidates.Faults(
            modeOwner = if (set.has(Fault.VOIP_MODE_OWNER)) set.ms(Fault.VOIP_MODE_OWNER).toInt() else null,
            captureNone = set.has(Fault.VOIP_CAPTURE_NONE),
            captureUnread = set.has(Fault.VOIP_CAPTURE_UNREAD),
            captureExtra = extra,
        )
    }

    private fun readProperty(): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, PROPERTY) as? String
    }.getOrNull()
}
