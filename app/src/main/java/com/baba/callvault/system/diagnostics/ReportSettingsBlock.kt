/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.data.isAfterCallAskOnOpen
import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.data.getAfterCallUnansweredHours
import com.baba.callvault.data.AppPreferences

/**
 * The report header's block of settings that skip, discard or delete calls (G12-A2, design W3-G12 §3.1, N2-091, #442): the master
 * switch, the contact filters, minimum length, after-call handling, retention, the space limit, hidden recordings, app calls, the apps
 * switched off, and the off-Wi-Fi mode, so a report answers "why was my call not recorded?" without a question back.
 *
 * Every value is a switch, a word of ours, a small number or a count. No number, name, path, folder or app that is not a known
 * calling app: an app switched off or marked as a calling app is NAMED only when [ReportPackages] knows it, and counted otherwise (a
 * dating, health or bank app's name is sensitive in a public report). A value that cannot be read prints `?`, never a default.
 */
object ReportSettingsBlock {

    const val HEADING = "--- Settings that skip, discard or delete calls ---"

    /** One line of the block: its label and a reader of its value. */
    class Item(val label: String, val read: () -> String)

    /** The app-list counts of the picker (G03-C, #442): calling apps, other apps, packages one bad read left out. */
    class AppListCounts(val calling: Int, val other: Int, val dropped: Int)

    /** The block for [p]. [appList] null: the list could not be read (said). [identityStreak] null: unread. */
    fun lines(
        p: AppPreferences, ourPackage: String, appList: AppListCounts?, identityStreak: Int?,
        wifiCalling: () -> String = { com.baba.callvault.services.recording.WifiCallProof.settingForReport() }, wdPlan: () -> String,
    ): List<String> = printable(items(p, ourPackage, appList, identityStreak, wdPlan, wifiCalling))

    /** Each item as `label: value`; a reader that throws prints `?`. */
    internal fun printable(items: List<Item>): List<String> =
        listOf(HEADING) + items.map { "${it.label}: ${runCatching { it.read() }.getOrDefault(UNREAD)}" }

    internal const val UNREAD = "?"

    internal fun items(
        p: AppPreferences, ourPackage: String, appList: AppListCounts?, identityStreak: Int?, wdPlan: () -> String,
        wifiCalling: () -> String = { UNREAD },
    ): List<Item> = listOf(
        Item("Master switch") { onOff(p.getRecordingState().isRecordingAllowed) },
        Item("Phone calls") { onOff(p.isCarrierRecordingEnabled()) },
        Item("Auto-record incoming / outgoing") { "${onOff(p.isAutoRecordIncomingEnabled())} / ${onOff(p.isAutoRecordOutgoingEnabled())}" },
        Item("Record from answer") { onOff(p.isRecordFromAnswerEnabled()) },
        Item("Ignore anonymous incoming") { onOff(p.isIgnoreAnonymousIncomingEnabled()) },
        Item("Ignore cross-country incoming / outgoing") { "${onOff(p.isIgnoreCrossCountryIncomingEnabled())} / ${onOff(p.isIgnoreCrossCountryOutgoingEnabled())}" },
        Item("Contacts mode incoming") { contacts(p.getIgnoreContactsModeIncoming().name, p.getIgnoredContactsIncoming().size, p.getRecordOnlyContactsIncoming().size) },
        Item("Contacts mode outgoing") { contacts(p.getIgnoreContactsModeOutgoing().name, p.getIgnoredContactsOutgoing().size, p.getRecordOnlyContactsOutgoing().size) },
        Item("Minimum length") { "${p.getMinDurationSeconds()} s" },
        Item("After the call: mode / ask style / unanswered") { "${p.getAfterCallMode().name} / ${p.getAfterCallAskStyle().name} / ${p.getAfterCallUnanswered().name} / ${p.getAfterCallUnansweredHours()}h / backup ${onOff(p.isAfterCallBackupWhileWaiting())} / on open ${onOff(p.isAfterCallAskOnOpen())}" },
        Item("Retention: linked / device days / Drive days / time") {
            "${onOff(p.isRetentionLinked())} / ${p.getRetentionLocalDays()} / ${p.getRetentionDriveDays()} / ${clock(p.getRetentionTimeHour(), p.getRetentionTimeMinute())}"
        },
        Item("Space limit") { "${p.getStorageCapBytes()} bytes" },
        Item("Hide recordings") { onOff(p.isHideRecordingsEnabled()) },
        Item("App calls: on / auto-start / apply ignored contacts") {
            "${onOff(p.isVoipRecordingEnabled())} / ${onOff(p.isVoipAutoStartEnabled())} / ${onOff(p.isVoipApplyIgnoredContactsEnabled())}"
        },
        Item("Apps switched off for recording") { packages(p.getVoipExcludedPackages(), ourPackage) },
        Item("Apps marked as calling apps") { packages(p.getVoipUserCallApps(), ourPackage) },
        Item("Offline recording (loopback)") { onOff(p.isOfflineRecordingEnabled()) },
        // BabApps #695: whether the phone's Wi-Fi Calling is on decides whether a Samsung carrier call can be recorded on VOICE_CALL at all.
        Item("Wi-Fi Calling (Android's IMS setting, read by the recorder)") { wifiCalling() },
        Item("Wireless debugging plan") { wdPlan() },
        Item("Trusted Wi-Fi") { com.baba.callvault.integrations.adb.TrustRunState.reportValue(p, android.os.SystemClock.elapsedRealtime()) }, // BabApps #554
        Item("App list") { appList?.let { "${it.calling} calling apps, ${it.other} other, ${it.dropped} not readable" } ?: UNREAD },
        Item("App-call identity unread streak") { identityStreak?.toString() ?: UNREAD },
    )

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    private fun contacts(mode: String, ignored: Int, recordOnly: Int) = "$mode (ignored $ignored, record-only $recordOnly)"

    private fun clock(hour: Int, minute: Int) = String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute)

    /** The known calling-app packages by name, a count for every other package. */
    internal fun packages(set: Set<String>, ourPackage: String): String {
        val named = set.filter { ReportPackages.isKept(it, ourPackage) }.sorted()
        val unnamed = set.size - named.size
        return buildString {
            append(set.size)
            if (set.isNotEmpty()) {
                append(" (")
                append(if (named.isEmpty()) "none named" else named.joinToString(", "))
                if (unnamed > 0 && named.isNotEmpty()) append("; $unnamed not named")
                append(")")
            }
        }
    }
}
