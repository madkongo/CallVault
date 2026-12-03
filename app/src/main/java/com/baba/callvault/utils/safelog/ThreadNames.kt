/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

/**
 * The names our own threads and bounded calls use (BabApps #484, F0a r2, security L2): a CLOSED list, so
 * [Arg.threadName] never prints a name made at runtime. ThreadNamesTest holds it equal to every `"cv-…"` literal in the
 * main sources. A name built as a prefix plus a counter prints only with a counter of digits; `cv-repair-` takes one
 * lower-case operation word (RepairFolder, OriginalsIo), then an optional counter.
 */
internal object ThreadNames {
    val NAMES: Set<String> = setOf(
        "cv-adb-connect",
        "cv-adb-drop",
        "cv-adb-drop-unanswered",
        "cv-adb-open-watchdog",
        "cv-adb-setting-write",
        "cv-after-call",
        "cv-after-call-keep-all",
        "cv-after-call-restore",
        "cv-always-on",
        "cv-app-pause-watch",
        "cv-arm-tcpip",
        "cv-auto-blocker",
        "cv-battery-allowlist",
        "cv-binder-sender",
        "cv-call-episodes",
        "cv-call-hold-read",
        "cv-callapp-live",
        "cv-cand-audio",
        "cv-cand-reflect",
        "cv-cand-telecom",
        "cv-diag-sync",
        "cv-disarm-tcpip",
        "cv-down-diagnosis",
        "cv-drive-copy",
        "cv-dump-reader",
        "cv-early-adbd-check",
        "cv-end",
        "cv-folder-check",
        "cv-folder-probe",
        "cv-folder-protection",
        "cv-free-space",
        "cv-grant-read",
        "cv-handoff-convert",
        "cv-handoff-drain",
        "cv-handoff-encode",
        "cv-handoff-host-release",
        "cv-handoff-prepare",
        "cv-handoff-release",
        "cv-hide-recordings",
        "cv-host-probe",
        "cv-identity-read",
        "cv-idle-return",
        "cv-delivery-read",
        "cv-keepalive-io",
        "cv-keepalive-launch",
        "cv-keepalive-mark",
        "cv-keepalive-rebind",
        "cv-keepalive-retry",
        "cv-keepalive-rewarm",
        "cv-keepalive-start-log",
        "cv-late-finish-read",
        "cv-late-start-players",
        "cv-launcher-kill",
        "cv-launcher-scan",
        "cv-level-decode",
        "cv-level-decode-close",
        "cv-live-any-zero-run",
        "cv-live-zero-run",
        "cv-live-zero-runs",
        "cv-logcat-grow",
        "cv-mic-diag",
        "cv-mic-diag-later",
        "cv-mic-privacy",
        "cv-mic-privacy-read",
        "cv-micop-heal",
        "cv-note-sync",
        "cv-orphan-check",
        "cv-orphan-watch",
        "cv-pair-handshake",
        "cv-pending-disarm",
        "cv-phone-profile",
        "cv-post-update-recover",
        "cv-probe-isrec",
        "cv-recorder-level",
        "cv-recorder-ping",
        "cv-recorder-setting-read",
        "cv-recorder-setting-write",
        "cv-recorder-start",
        "cv-recording-clients-read",
        "cv-release-ping",
        "cv-repair-reference",
        "cv-retake-captures",
        "cv-retired-switches",
        "cv-ring-listener-access",
        "cv-self-managed-read",
        "cv-selfcheck-run",
        "cv-setting-done",
        "cv-setting-read",
        "cv-setting-same",
        "cv-shell-probe",
        "cv-shell-read",
        "cv-shizuku-back",
        "cv-shizuku-dead",
        "cv-shizuku-heal",
        "cv-shizuku-origin",
        "cv-shizuku-probe",
        "cv-shizuku-shell",
        "cv-shutdown-reading",
        "cv-shutdown-wd",
        "cv-stale-kill",
        "cv-stale-ps",
        "cv-stale-scan",
        "cv-startup-read",
        "cv-startup-sync",
        "cv-handover-stale",
        "cv-swap-bound",
        "cv-switch-destroy",
        "cv-switch-gate-isrec",
        "cv-switch-voip-arm",
        "cv-sync-sched-log",
        "cv-takeover-ask",
        "cv-takeover-mode",
        "cv-takeover-notice",
        "cv-takeover-open",
        "cv-takeover-read",
        "cv-takeover-relay",
        "cv-takeover-stop",
        "cv-takeover-trace",
        "cv-takeover-write",
        "cv-tile-apply",
        "cv-transcribe",
        "cv-transport-change",
        "cv-update-confirm",
        "cv-update-watch",
        "cv-update-cache-prune",
        "cv-usb-action",
        "cv-usb-off-log",
        "cv-usb-off-settle",
        "cv-usbdefault-calm",
        "cv-usbdefault-refresh",
        "cv-voip-answer-poll",
        "cv-voip-caller",
        "cv-voip-diagnostics",
        "cv-voip-end-for-call",
        "cv-voip-finish-read",
        "cv-voip-not-ready-check",
        "cv-voip-orphan-check",
        "cv-voip-owners",
        "cv-voip-rearm",
        "cv-voip-start",
        "cv-voip-start-fact",
        "cv-voip-start-id",
        "cv-voip-start-retry",
        "cv-wd-action",
        "cv-wd-answer",
        "cv-wd-evidence",
        "cv-wd-focus",
        "cv-wd-latch-init",
        "cv-wd-ledger-init",
        "cv-wd-read",
        "cv-wd-records",
        "cv-wd-watch",
        "cv-wifi-approve",
        "cv-wifi-join-watch",
        "cv-backup-check",
        "cv-repair-folder-check",
        "cv-repair-size",
        "cv-repair-find",
        "cv-repair-delete",
        "cv-repair-key",
        "cv-repair-open",
        "cv-repair-copy",
        "cv-drive-copy",
        "cv-repair-mtime",
    )

    /** Prefixes whose tail is a counter. */
    val COUNTED: Set<String> = setOf("cv-port-scan-")

    const val REPAIR = "cv-repair-"

    private const val MAX_DIGITS = 6
    private const val MAX_WORD = 16

    fun isOurs(name: String): Boolean {
        if (name in NAMES) return true
        COUNTED.firstOrNull { name.startsWith(it) }?.let { p -> return digits(name.substring(p.length)) }
        if (!name.startsWith(REPAIR)) return false
        val tail = name.substring(REPAIR.length)
        val word = tail.substringBefore('-')
        val counter = tail.substringAfter('-', "")
        return word.length in 1..MAX_WORD && word.all { it in 'a'..'z' } && (counter.isEmpty() && !tail.endsWith("-") || digits(counter))
    }

    private fun digits(t: String) = t.length in 1..MAX_DIGITS && t.all { it in '0'..'9' }
}
