/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class CallEndLines(override val text: String) : LogTemplate {
    SPEAKER_TRACK("speaker_track {} path={} captureCh={} encodeCh={} separation={} changes={} soloA_ms={} soloB_ms={} both_ms={} silence_ms={} publish={} reason={}"),
    SPEAKER_STORE("speaker_store {} collect={} upsert={}"),
    SPEAKER_NO_STAMP("stamp=unknown"),
    CALL_LINE("call: {}"),
    PROBE_START("end-of-call duration probe start ({}): {}"),
    PROBE_END("end-of-call duration probe end ({}): {} elapsed={}ms result={}ms"),
    CATALOG_START("catalog write start: {} size={}"),
    CATALOG_DONE("catalog write done: {} size={} elapsed={}ms"),
    CATALOG_FAILED("catalog write FAILED: {} size={} elapsed={}ms {}"),
    SLOW_ROW_PROBE("slow list duration probe: {} length={} elapsed={}ms result={}ms"),
    START_FAILED("call start FAILED: {} recorderConnected={} adbd={}"),
    CAPTURE_PATH("capture path: {} mode={} source={} codec={}"),
    CAPTURE_SETTING_UNKNOWN("capture setting not known to this version, default used: source={} codec={}"),
    CAPTURE_PATH_APP_CALL_MIX("app-call mix (daemon)"),
    CAPTURE_PATH_HANDOFF("handoff (resilient)"),
    CAPTURE_PATH_DAEMON_DIRECT("daemon direct AudioRecord"),
    CAPTURE_PATH_DAEMON_SCRCPY("daemon scrcpy (muxer)"),
    CAPTURE_PATH_LOCAL_SCRCPY("local scrcpy over ADB (muxer)"),
    CAPTURE_PATH_VOIP_DAEMON("VoIP (daemon startVoipRecording)"),
    CAPTURE_PATH_OTHER("<path>"),
    UNREAD_VALUE("?"),
    SOURCE_VOIP("voip"),
    SHARE_IMPORT_PROVIDER_UNREADABLE("share import: provider unreadable"),
    PROVIDER_MORE_REFUSED("recorder provider: more refused callers"),
    PROVIDER_REFUSED_APP_KNOWN("recorder provider: refused a call from another app (known method) ×{}"),
    PROVIDER_REFUSED_APP_UNKNOWN("recorder provider: refused a call from another app (unknown method) ×{}"),
    PROVIDER_REFUSED_SHELL_KNOWN("recorder provider: refused a call from shell (known method) ×{}"),
    PROVIDER_REFUSED_SHELL_UNKNOWN("recorder provider: refused a call from shell (unknown method) ×{}"),
    PROVIDER_REFUSED_ROOT_KNOWN("recorder provider: refused a call from root (known method) ×{}"),
    PROVIDER_REFUSED_ROOT_UNKNOWN("recorder provider: refused a call from root (unknown method) ×{}"),
    HTTPS_REFUSED("network: request refused before sending ({})"),
    HTTP_OK_REQUEUED("transcription: queued again after the http OK ({})"),
    HTTP_OK_ONE_NOW("transcription: one recording sent now on an OK that is not kept"),
    HTTP_OK_EVERY_NETWORK("transcription: plain http to the custom server allowed on every network; the address was private: {}"),
    HTTP_OK_FORGOTTEN("transcription: the plain http OKs for the custom server were forgotten"),
    RC_READY_REPLAYED("recorder ready replayed: the recorder came before the application's start finished, age={}ms handover={}"),
    RC_READY_STALE("recorder ready skipped: that recorder was replaced or gone, age={}ms"),
    RC_DAEMON_READY_FAILED("recorder ready work failed: {}"),
    RC_READY_STEP_FAILED("recorder ready step {} failed: {}"),
    VOIP_ARM_FAILED("VoIP arm failed: {}"),
    RC_VOIP_ARMED_UNKNOWN("recorder replayed: whether its VoIP policy was already armed is unknown, stamped as a fresh recorder"),
    ;
    override val area get() = "CALL_END"
}
