/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.test.core.app.ApplicationProvider
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.data.PrivilegedMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every user setting answers two questions, in writing, before it can ship:
 *
 *  1. **Onboarding** — is it offered in the setup wizard (which can never be re-run), and on which step;
 *     or why is it Settings-only?
 *  2. **Modes** — does it work in both privileged modes, or is it gated by a [ModeCapability] (greyed in
 *     Settings, turned off on the way into a mode that cannot honour it, restored on the way out)?
 *
 * The maintainer kept having to ask both after every feature. This makes forgetting fail the build: a new
 * exportable setting or a new gated switch with no row here fails; a row whose gate disagrees with what
 * the mode switch actually does fails; a row naming a wizard step that no longer exists fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingDecisionsTest {

    private sealed interface Onboarding
    private data class Wizard(val step: WizardStep) : Onboarding
    private data class SettingsOnly(val why: String) : Onboarding
    private data class Decision(val onboarding: Onboarding, val gate: ModeCapability? = null)

    /** Keyed by the exportable preference key, or by the gated switch's id for device-only switches. */
    private val decisions: Map<String, Decision> = mapOf(
        // Recording automation
        "carrier_recording_enabled" to Decision(Wizard(WizardStep.AUTO_RECORD)),
        "auto_record_incoming" to Decision(Wizard(WizardStep.AUTO_RECORD)),
        "auto_record_outgoing" to Decision(Wizard(WizardStep.AUTO_RECORD)),
        "record_from_answer" to Decision(SettingsOnly("a refinement of outgoing recording; the default is right for most")),
        "record_auto_sim" to Decision(SettingsOnly("all SIMs or one SIM; all by default so existing installs record every call")),
        // Keep or delete after the call (2026-11-06): a way of working a new user would never discover alone.
        "after_call_mode" to Decision(Wizard(WizardStep.AUTO_RECORD)),
        "after_call_ask_style" to Decision(Wizard(WizardStep.AUTO_RECORD)), // shown once Ask is on (maintainer, 2026-11-07)
        "after_call_unanswered" to Decision(SettingsOnly("only matters once Ask is on; sensible default")),
        "after_call_unanswered_hours" to Decision(SettingsOnly("a timing detail with a safe default (24 hours)")),
        "after_call_backup_while_waiting" to Decision(SettingsOnly("on is the safe default; off is a privacy choice made once Ask is in use")),
        "after_call_ask_on_open" to Decision(Wizard(WizardStep.AUTO_RECORD)), // under the Ask switch beside "How to ask"
        // Who to record / ignore
        "ignore_anonymous_incoming" to Decision(SettingsOnly("per-person rules need the user to know their callers first")),
        "ignore_cross_country_incoming" to Decision(SettingsOnly("per-person rules")),
        "ignore_cross_country_outgoing" to Decision(SettingsOnly("per-person rules")),
        "ignore_contacts_mode_incoming" to Decision(SettingsOnly("per-person rules")),
        "ignore_contacts_mode_outgoing" to Decision(SettingsOnly("per-person rules")),
        "ignored_contacts_incoming" to Decision(SettingsOnly("per-person rules")),
        "ignored_contacts_outgoing" to Decision(SettingsOnly("per-person rules")),
        "voip_apply_ignored_contacts" to Decision(SettingsOnly("#51: only means something once an ignore list exists")),
        "record_only_contacts_incoming" to Decision(SettingsOnly("per-person rules")),
        "record_only_contacts_outgoing" to Decision(SettingsOnly("per-person rules")),
        // Audio + file naming
        "audio_source" to Decision(SettingsOnly("advanced; the default source is the measured best")),
        "audio_codec" to Decision(Wizard(WizardStep.AUDIO)),
        "audio_bitrate" to Decision(Wizard(WizardStep.AUDIO)),
        // #74 (2026-11-08): for people who transcribe each side elsewhere. It doubles the file and puts
        // one side in each ear on headphones — a wrong default for a new user. No mode gate: both hosts
        // record directly since ShellAttribution, so it works in standalone and Shizuku alike.
        "record_stereo" to Decision(SettingsOnly("#74: power-user choice; doubles file size, one side per ear on headphones")),
        "file_name_template" to Decision(Wizard(WizardStep.FILE_NAME)),
        // UI
        "theme_mode" to Decision(SettingsOnly("appearance; visible and changeable any time")),
        // BabApps item 131: ON by default (Material You on Android 12+); a stored choice is kept.
        "dynamic_color" to Decision(SettingsOnly("appearance; on by default, changeable any time")),
        // BabApps item 133: which page the app opens on (Hub by default). A viewing preference that a new
        // user has no opinion on before they have used the app, and the wizard cannot be re-run.
        "start_page" to Decision(SettingsOnly("viewing preference; the hub default is right until the user has a favourite page; Settings ▸ App")),
        "show_toasts" to Decision(SettingsOnly("appearance")),
        "vibration_enabled" to Decision(SettingsOnly("appearance")),
        // Retention / storage policy
        "retention_linked" to Decision(SettingsOnly("deleting recordings is never set up on day one")),
        "retention_local_days" to Decision(SettingsOnly("retention")),
        "retention_drive_days" to Decision(SettingsOnly("retention")),
        "retention_time_hour" to Decision(SettingsOnly("retention")),
        "retention_time_minute" to Decision(SettingsOnly("retention")),
        "storage_cap_bytes" to Decision(SettingsOnly("retention")),
        "min_duration_seconds" to Decision(SettingsOnly("a filter worth setting only once short calls annoy")),
        "write_metadata_file" to Decision(SettingsOnly("only for users of BCR-compatible tools")),
        "show_sim_label" to Decision(SettingsOnly("only matters on dual-SIM phones; off by default")),
        "write_transcript_sidecar" to Decision(SettingsOnly("PC-backup users; changeable any time and back-fills")),
        "hide_recordings" to Decision(SettingsOnly("ON for new installs (E1, written at first start, applied when the wizard picks the folder); existing installs keep theirs and get a one-time Home card; changeable any time")),
        "keep_originals_after_merge" to Decision(SettingsOnly("inert legacy import key, no user decision")),
        // #539 trash bin: safe defaults (30 days; ask each time), getting them wrong costs no recording, and the first delete
        // shows the feature (the dialog's trash line names the keep time; Remember my choice sets the second). No mode gate.
        "trash_keep_days" to Decision(SettingsOnly("#539: safe default 30 days; visible on the first delete; Settings ▸ Cleaning up")),
        "delete_default" to Decision(SettingsOnly("#539: Ask each time by default; the delete dialog's Remember my choice sets it")),
        // G16 §4.2 (#343): the row appears only once a backup run met audio CallVault did not write; off keeps a stranger's file private.
        // G16 §4.1 (#371): for people on metered mobile data; off keeps today's behaviour (any network that is not roaming).
        "drive_wifi_only" to Decision(SettingsOnly("G16 #371: a data-cost choice next to the upload schedule; off keeps today's behaviour")),
        "backup_other_audio" to Decision(SettingsOnly("G16 #343: shown only when the folder holds audio CallVault did not write; off is the private default")),
        // Sync schedule
        "sync_schedule_mode" to Decision(Wizard(WizardStep.SCHEDULE)),
        "sync_time_hour" to Decision(Wizard(WizardStep.SCHEDULE)),
        "sync_time_minute" to Decision(Wizard(WizardStep.SCHEDULE)),
        "sync_day_of_week" to Decision(Wizard(WizardStep.SCHEDULE)),
        // Transcription + summary policy
        "transcription_mode" to Decision(Wizard(WizardStep.TRANSCRIPTION)),
        "transcription_hour" to Decision(SettingsOnly("a refinement of the transcription mode chosen in the wizard")),
        "transcription_minute" to Decision(SettingsOnly("as above")),
        "transcription_requires_charging" to Decision(SettingsOnly("as above")),
        "transcription_batch_limit" to Decision(SettingsOnly("as above")),
        "transcription_confirm_before_run" to Decision(SettingsOnly("as above")),
        "transcription_model_id" to Decision(Wizard(WizardStep.TRANSCRIPTION)),
        "transcription_language" to Decision(Wizard(WizardStep.TRANSCRIPTION)),
        "transcription_ask_language" to Decision(SettingsOnly("for multilingual phones, after the pin is chosen")),
        // After each call: all SIMs or one SIM (issue #81, PR #85).
        "transcription_after_call_sim" to Decision(SettingsOnly("all SIMs or one SIM; all by default, and only for after-each-call")),
        "summary_confirm_requirements" to Decision(SettingsOnly("asked at the first summary; BabApps item 131: no switch now, the Summaries card's ⓘ popup holds the checkbox")),
        "summary_language" to Decision(SettingsOnly("BabApps item 135: editable in Settings; default 'Same as the call' needs no choice, and the wizard has no summaries step")),
        // App (VoIP) calls
        "voip_recording_enabled" to Decision(Wizard(WizardStep.AUTO_RECORD), ModeCapability.VOIP_RECORDING),
        "voip_auto_start" to Decision(Wizard(WizardStep.AUTO_RECORD), ModeCapability.VOIP_RECORDING),
        "voip_excluded_packages" to Decision(SettingsOnly("per-app choice, once app calls are on")),
        // G02-D3 D3-1 (#393): ON by default, so a new user needs no choice; it is an opt-out for a user who does not want the loopback policy armed for
        // carrier calls (the wizard cannot be re-run, so it is a Settings row). Not a gated switch: the arm checks the capability itself and the row
        // greys out below Android 14, but nothing is ever auto-switched off by a mode change.
        "wifi_both_sides" to Decision(SettingsOnly("D3-1: on by default; the Settings ▸ Recording opt-out keeps the policy disarmed for carrier calls")),
        "voip_user_call_apps" to Decision(SettingsOnly("advanced: only matters after a normal-mode voice pair was seen, and the wizard cannot be re-run; mode-independent")),
        // Updates
        "update_check_enabled" to Decision(Wizard(WizardStep.UPDATES)),
        // Device-only gated switches (not exported), by their GatedSwitch id
        "handoff_persist" to Decision(Wizard(WizardStep.EXPERIMENTAL), ModeCapability.RESILIENT_RECORDING),
        "voip_recording" to Decision(Wizard(WizardStep.AUTO_RECORD), ModeCapability.VOIP_RECORDING),
        "offline_recording" to Decision(Wizard(WizardStep.RELIABILITY), ModeCapability.OFFLINE_RECORDING),
        "persistent_server" to Decision(SettingsOnly("legacy keep-alive switch"), ModeCapability.DAEMON_KEEP_ALIVE),
        "wd_disable_when_idle" to Decision(SettingsOnly("transport detail"), ModeCapability.WIRELESS_DEBUGGING_CONTROL),
        // Where to transcribe (#48). Device-only (not exported): the wizard cannot be re-run and has no
        // place to paste a key, and sending call audio away is a choice made knowingly, in Settings.
        "transcription_service" to Decision(SettingsOnly("#48: needs the user's own key, pasted in Settings; never in the wizard")),
        "transcription_cloud_mobile_data" to Decision(SettingsOnly("#48: only shown under a chosen cloud service")),
        "transcription_cloud_consent" to Decision(SettingsOnly("#48: asked by the consent dialog when a service is first chosen")),
        // W3-G13 §2.5/§17.6: the http OK for the custom server, asked in Settings when an http address needs it; works in both modes.
        "transcription_custom_http_consent_host" to Decision(SettingsOnly("G13-A: asked by the http dialog of the Custom (advanced) address")),
        "transcription_custom_http_consent_networks" to Decision(SettingsOnly("G13-A: asked by the http dialog of the Custom (advanced) address")),
        "transcription_custom_base_url" to Decision(SettingsOnly("#48: Custom (advanced) only")),
        "transcription_custom_model" to Decision(SettingsOnly("#48: Custom (advanced) only")),
        "wd_auto_approve_network" to Decision(
            // BabApps #554: no wizard step; the wizard's offline step says it in one sentence (S-14).
            SettingsOnly("derived default: on with offline recording in standalone; greyed with S-2 while offline recording is off"),
            ModeCapability.WIFI_NETWORK_APPROVAL,
        ),
        // Stay paired for good (2026-11-22): device-only. Asked ONCE on Home after setup (the wizard is not
        // blocked, and the question needs the pairing the wizard has just made), then a switch in Settings.
        "keep_paired_answer" to Decision(SettingsOnly("asked once by a dialog on Home after onboarding, so no wizard step blocks setup; Settings ▸ Connection ▸ Stay paired for good holds the switch")),
        "keep_paired_original_ms" to Decision(SettingsOnly("bookkeeping: the Android value the switch restores")),
        "wd_never_turn_off" to Decision(
            SettingsOnly("power-user setting, built-in mode only"),
            ModeCapability.WIRELESS_DEBUGGING_CONTROL,
        ),
        // G04-E (#124): the third key of the Wireless debugging choice. Advanced and costs call starts (the first seconds, app calls), so the
        // wizard names it in ONE line (strings g04e_wizard_wd_hint, hidden in Shizuku mode) and never makes it a step.
        // Design 2026-12-10 §5.17 (D8): the call watch's beta switch. Settings-only, shown only when the build flag is on, OFF by default
        // until the owner's phone test passes; all three modes (the recorder checks its own coverage cell per mode).
        "call_watch_enabled" to Decision(SettingsOnly("beta behind the build flag, default OFF until the owner's phone test; Settings ▸ Recording")),
        "wd_during_calls" to Decision(
            SettingsOnly("opt-in, advanced, costs call starts: the wizard's connection step points to Settings ▸ Connection in one line; built-in mode only"),
            ModeCapability.WIRELESS_DEBUGGING_CONTROL,
        ),
    )

    private val prefs = AppPreferences(ApplicationProvider.getApplicationContext())
    private val gated = prefs.gatedSwitchCapabilities()

    /** User settings kept off the export on purpose, each still owed an onboarding decision. */
    private val deviceOnlySettings = setOf(
        "transcription_service", "transcription_cloud_mobile_data", "transcription_cloud_consent",
        "transcription_custom_base_url", "transcription_custom_model",
        // The http OK is about this phone's networks (salted keys): never exported (W3-G13 §2.5).
        "transcription_custom_http_consent_host", "transcription_custom_http_consent_networks",
        "keep_paired_answer", "keep_paired_original_ms",
        // Names a SIM on this phone by its id; an import could pick a different SIM elsewhere (PR #85 review).
        "transcription_after_call_sim",
        "record_auto_sim",
        // Design 2026-12-10 §5.17 (kill switch): a beta for this phone, behind the build flag; never carried to another phone.
        "call_watch_enabled",
    )

    @Test
    fun `device-only settings are real keys and stay out of the export`() {
        val ids = AppPreferences.Key.entries.map { it.id }.toSet()
        deviceOnlySettings.forEach {
            assertTrue("$it is not a Key", it in ids)
            assertTrue("$it must not be exported", it !in AppPreferences.EXPORTABLE_KEYS)
        }
    }

    @Test
    fun `every user setting and every gated switch has a written decision`() {
        val required = AppPreferences.EXPORTABLE_KEYS + gated.keys + deviceOnlySettings
        val missing = required - decisions.keys
        val stale = decisions.keys - required
        assertTrue("Decide onboarding + modes for: $missing", missing.isEmpty())
        assertTrue("Decisions for settings that no longer exist: $stale", stale.isEmpty())
    }

    @Test
    fun `every declared mode gate is the one the mode switch enforces`() {
        gated.forEach { (id, capability) ->
            assertEquals("gate of $id", capability, decisions.getValue(id).gate)
        }
        decisions.filterValues { it.gate != null }.keys.filter { it in gated.keys }.forEach { id ->
            assertEquals("gate of $id", gated[id], decisions.getValue(id).gate)
        }
    }

    @Test
    fun `every wizard step named here is one the wizard shows in at least one mode`() {
        val shown = (wizardSteps(usesDrive = true, usesEmbeddedAdb = true) +
            wizardSteps(usesDrive = true, usesEmbeddedAdb = false)).toSet()
        decisions.forEach { (key, d) ->
            val step = (d.onboarding as? Wizard)?.step ?: return@forEach
            assertTrue("$key names wizard step $step, which is never shown", step in shown)
        }
    }

    @Test
    fun `a wizard step that Shizuku mode hides only carries settings Shizuku mode cannot use`() {
        // If the wizard drops a step in Shizuku mode, a setting on it that DOES work in Shizuku mode would
        // never be offered to a Shizuku user — the onboarding gap this test exists to catch.
        val shizukuSteps = wizardSteps(usesDrive = true, usesEmbeddedAdb = false).toSet()
        decisions.forEach { (key, d) ->
            val step = (d.onboarding as? Wizard)?.step ?: return@forEach
            if (step !in shizukuSteps) {
                val gate = d.gate
                assertTrue(
                    "$key is on $step, hidden in Shizuku mode, yet works there",
                    gate != null && !gate.isAvailableIn(PrivilegedMode.SHIZUKU),
                )
            }
        }
    }

    @Test
    fun `every setting that can make the app delete more has a decision row and a deleting rule`() {
        // G09-B: each of these is asked before it deletes more (DeletingChangeRules). A new one must be added here AND to a Kind.
        val deleting = mapOf(
            "retention_local_days" to PendingDeletingChange.Kind.LOCAL,
            "retention_drive_days" to PendingDeletingChange.Kind.DRIVE,
            "retention_linked" to PendingDeletingChange.Kind.LINK,
            "storage_cap_bytes" to PendingDeletingChange.Kind.CAP,
            "after_call_mode" to PendingDeletingChange.Kind.ASK_PAIR,
            "after_call_unanswered" to PendingDeletingChange.Kind.ASK_PAIR,
            "after_call_unanswered_hours" to PendingDeletingChange.Kind.ASK_DELAY,
        )
        deleting.keys.forEach { assertTrue("$it has no decision row", it in decisions) }
        val covered = deleting.values.toSet() + PendingDeletingChange.Kind.LINKED_PERIOD // the linked view's one period sets local and drive
        assertEquals("a Kind with no setting", PendingDeletingChange.Kind.values().toSet(), covered)
    }
}
