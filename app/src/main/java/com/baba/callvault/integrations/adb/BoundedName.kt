/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * The closed names of the bounded calls (BabApps #484 A2). The text of a name is its template's, so the key a call is held under, the
 * thread it runs on and the word a log line says are one string, and no caller can make a name at run time.
 */
internal enum class BoundedName(val word: MiscLines) {
    STALE_PS(MiscLines.BC_STALE_PS),
    STALE_KILL(MiscLines.BC_STALE_KILL),
    STALE_SCAN(MiscLines.BC_STALE_SCAN),
    SWITCH_DESTROY(MiscLines.BC_SWITCH_DESTROY),
    SWITCH_VOIP_ARM(MiscLines.BC_SWITCH_VOIP_ARM),
    SWITCH_GATE_ISREC(MiscLines.BC_SWITCH_GATE_ISREC),
    LATE_START_PLAYERS(MiscLines.BC_LATE_START_PLAYERS),
    TAKEOVER_MODE(MiscLines.BC_TAKEOVER_MODE),
    TAKEOVER_ASK(MiscLines.BC_TAKEOVER_ASK),
    TAKEOVER_STOP(MiscLines.BC_TAKEOVER_STOP),
    TAKEOVER_TRACE(MiscLines.BC_TAKEOVER_TRACE),
    CAND_REFLECT(MiscLines.BC_CAND_REFLECT),
    CAND_AUDIO(MiscLines.BC_CAND_AUDIO),
    CAND_TELECOM(MiscLines.BC_CAND_TELECOM),
    WD_EVIDENCE(MiscLines.BC_WD_EVIDENCE),
    WD_RECORDS(MiscLines.BC_WD_RECORDS),
    SHUTDOWN_WD(MiscLines.BC_SHUTDOWN_WD),
    RECORDER_LEVEL(MiscLines.BC_RECORDER_LEVEL),
    WD_LEDGER_INIT(MiscLines.BC_WD_LEDGER_INIT),
    WD_LATCH_INIT(MiscLines.BC_WD_LATCH_INIT),
    LAUNCHER_SCAN(MiscLines.BC_LAUNCHER_SCAN),
    LAUNCHER_KILL(MiscLines.BC_LAUNCHER_KILL),
    RECORDER_PING(MiscLines.BC_RECORDER_PING),
    RECORDER_SETTING_READ(MiscLines.BC_RECORDER_SETTING_READ),
    RECORDER_SETTING_WRITE(MiscLines.BC_RECORDER_SETTING_WRITE),
    LATE_FINISH_READ(MiscLines.BC_LATE_FINISH_READ),
    LEVEL_DECODE(MiscLines.BC_LEVEL_DECODE),
    RELEASE_PING(MiscLines.BC_RELEASE_PING),
    ADB_SETTING_WRITE(MiscLines.BC_ADB_SETTING_WRITE),
    PAIR_HANDSHAKE(MiscLines.BC_PAIR_HANDSHAKE),
    MIC_PRIVACY_READ(MiscLines.BC_MIC_PRIVACY_READ),
    REPAIR_REFERENCE(MiscLines.BC_REPAIR_REFERENCE),
    REPAIR_FOLDER_CHECK(MiscLines.BC_REPAIR_FOLDER_CHECK),
    REPAIR_SIZE(MiscLines.BC_REPAIR_SIZE),
    REPAIR_FIND(MiscLines.BC_REPAIR_FIND),
    REPAIR_DELETE(MiscLines.BC_REPAIR_DELETE),
    REPAIR_KEY(MiscLines.BC_REPAIR_KEY),
    REPAIR_OPEN(MiscLines.BC_REPAIR_OPEN),
    REPAIR_COPY(MiscLines.BC_REPAIR_COPY),
    REPAIR_MTIME(MiscLines.BC_REPAIR_MTIME),
    PUBLISH_FOLDER_STEP(MiscLines.BC_PUBLISH_FOLDER_STEP),
    STAGING_REGISTER_READ(MiscLines.BC_STAGING_REGISTER_READ),
    STAGING_REGISTER_WRITE(MiscLines.BC_STAGING_REGISTER_WRITE),
    BATTERY_ALLOWLIST(MiscLines.BC_BATTERY_ALLOWLIST),
    CALL_HOLD_READ(MiscLines.BC_CALL_HOLD_READ),
    ORIGIN_READ(MiscLines.BC_ORIGIN_READ),
    PROBE_ISREC(MiscLines.BC_PROBE_ISREC),
    VOIP_START_RETRY(MiscLines.BC_VOIP_START_RETRY),
    VOIP_CANDIDATES(MiscLines.BC_VOIP_CANDIDATES),
    VOIP_CANDIDATES_JOB(MiscLines.BC_VOIP_CANDIDATES_JOB),
    VOIP_START_ID(MiscLines.BC_VOIP_START_ID),
    VOIP_CALLER(MiscLines.BC_VOIP_CALLER),
    VOIP_START_FACT(MiscLines.BC_VOIP_START_FACT),
    VOIP_FINISH_READ(MiscLines.BC_VOIP_FINISH_READ),
    RECORDING_CLIENTS_READ(MiscLines.BC_RECORDING_CLIENTS_READ),
    LIVE_ZERO_RUN(MiscLines.BC_LIVE_ZERO_RUN),
    LIVE_ZERO_RUNS(MiscLines.BC_LIVE_ZERO_RUNS),
    LIVE_ANY_ZERO_RUN(MiscLines.BC_LIVE_ANY_ZERO_RUN),
    BACKUP_CHECK(MiscLines.BC_BACKUP_CHECK),
    VOIP_IGNORE_CONTACTS(MiscLines.BC_VOIP_IGNORE_CONTACTS),
    LEVEL_DECODE_CLOSE(MiscLines.BC_LEVEL_DECODE_CLOSE),
    HANDOFF_PREPARE(MiscLines.BC_HANDOFF_PREPARE),
    DRIVE_COPY(MiscLines.BC_DRIVE_COPY),
    SHUTDOWN_READING(MiscLines.BC_SHUTDOWN_READING),
    RETAKE_CAPTURES(MiscLines.BC_RETAKE_CAPTURES),
    SELF_MANAGED_READ(MiscLines.BC_SELF_MANAGED_READ),
    VOIP_ANSWER_POLL(MiscLines.BC_VOIP_ANSWER_POLL),
    UPDATE_CONFIRM(MiscLines.BC_UPDATE_CONFIRM),
    HANDOVER_STALE(MiscLines.BC_HANDOVER_STALE),
    UPDATE_WATCH(MiscLines.BC_UPDATE_WATCH),
    STARTUP_READ(MiscLines.BC_STARTUP_READ),
    SELF_CHECK(MiscLines.BC_SELF_CHECK),
    STARTUP_SYNC(MiscLines.BC_STARTUP_SYNC),
    ;

    val key: String get() = word.text
}
