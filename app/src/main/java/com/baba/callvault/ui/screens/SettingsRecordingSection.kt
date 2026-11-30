/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.ui.common.rememberResumeCount
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.baba.callvault.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.scrcpy.AUDIO_BIT_RATE_OPTIONS
import com.baba.callvault.integrations.scrcpy.RECOMMENDED_AUDIO_BIT_RATE
import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.ui.common.ContactSelectionDialog
import com.baba.callvault.ui.common.FileNameFormatDialog
import com.baba.callvault.ui.common.M3DropdownField
import com.baba.callvault.ui.common.OptionItem
import com.baba.callvault.ui.viewmodels.ContactPickerViewModel
import com.baba.callvault.ui.viewmodels.SettingsActions
import com.baba.callvault.utils.fileNameTemplateExample
import com.baba.callvault.utils.presetForTemplateOrFirst
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import com.baba.callvault.data.voip.VoipAppPolicy
import androidx.compose.ui.platform.LocalInspectionMode

/** Shows the audio source, codec, and bit-rate dropdowns.
 *
 * The audio-source list is generated from [ScrcpyAudioSource.entries] with debug-only entries
 * ([ScrcpyAudioSource.isDebugOnly]) always hidden. Items whose
 * [ScrcpyAudioSource.minApi]/[ScrcpyAudioSource.maxApi] range does not include the current
 * device's API level are shown grayed out and cannot be selected.
 *
 * @param preferences   The [AppPreferences] instance to read data from.
 * @param updateTrigger Trigger value to force recomposition when settings change.
 * @param actions       Implementation of [SettingsActions] to handle user interaction.
 */
@Composable
internal fun AudioSection(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions, expanded: Boolean, onToggle: () -> Unit) {

    val audioSource = remember(updateTrigger) { preferences.getAudioSource() }
    val audioCodec = remember(updateTrigger) { preferences.getAudioCodec() }
    val savedBitRate = remember(updateTrigger) { preferences.getAudioBitRate() }
    val recordStereo = remember(updateTrigger) { preferences.getRecordStereo() }

    SettingsSection(title = stringResource(R.string.settings_section_audio), expanded = expanded, onToggle = onToggle) {
        val currentSdk = Build.VERSION.SDK_INT

        // Build the source list from the enum, always hiding debug-only entries.
        // Items that require an API level not available on this device are shown as disabled.
        // `voice-call` is flagged in the list the same way the recommended bit rate is, because the
        // four sources are not peers however evenly the dropdown presents them. Measured on a OnePlus 9
        // Pro, 2026-08-25, same call and same clip: voice-call captures two channels at -42 dB with
        // speaker attribution; `mic-voice-communication` captures ONE channel at -51.7 dB, is barely
        // audible, and silently produces no speaker turns at all — there is nothing to attribute. The
        // others exist for devices where voice-call is unavailable, which is worth keeping and worth
        // saying at the point where someone picks one.
        val recommendedSourceLabel = stringResource(R.string.general_recommended)
        val audioSourceOptions = ScrcpyAudioSource.entries
            .filter { !it.isDebugOnly }
            .map { source ->
                val title = stringResource(source.titleResId)
                OptionItem(
                    key         = source.cliKey,
                    label       = if (source == ScrcpyAudioSource.VOICE_CALL) {
                        "$title ($recommendedSourceLabel)"
                    } else {
                        title
                    },
                    description = stringResource(source.descriptionResId),
                    // Enabled only when the current SDK is within the source's API range.
                    enabled     = currentSdk >= source.minApi &&
                                  (source.maxApi == null || currentSdk <= source.maxApi)
                )
            }

        // The row shows what the engine records: a stored key this version does not know reads as the default, and says so (G09-A N3).
        val resolvedSource = AudioSettingResolver.source(audioSource, currentSdk)
        val selectedAudio = audioSourceOptions.find { it.key == resolvedSource.value.cliKey }
            ?: audioSourceOptions.first()

        WithInfo(stringResource(R.string.settings_audio_source), joinExplanations(selectedAudio.description, if (resolvedSource.kind == AudioSettingResolver.Kind.UNKNOWN) stringResource(R.string.g09_audio_source_unknown) else null)) {
        DropdownRow {
            M3DropdownField(
                label    = stringResource(R.string.settings_audio_source),
                selected = selectedAudio,
                options  = audioSourceOptions,
                onOptionSelected = { actions.setAudioSource(it.key) }
            )
            // Show the description of the currently selected audio source below the dropdown.
            selectedAudio.description?.let { desc ->
                HintExplanation(desc)
            }
            if (resolvedSource.kind == AudioSettingResolver.Kind.UNKNOWN) HintExplanation(stringResource(R.string.g09_audio_source_unknown))
        }
        }

        val codecOptions = ScrcpyAudioCodec.entries
            .map { OptionItem(it.cliKey, stringResource(it.titleResId)) }

        val resolvedCodec = AudioSettingResolver.codec(audioCodec)
        val showsAacAdvice = !LocalInspectionMode.current && audioCodec != ScrcpyAudioCodec.AAC.cliKey
        val aacAdvice = stringResource(R.string.settings_audio_bitrate_recommendation)
        WithInfo(stringResource(R.string.settings_audio_codec), joinExplanations(aacAdvice.takeIf { showsAacAdvice }, if (resolvedCodec.kind == AudioSettingResolver.Kind.UNKNOWN) stringResource(R.string.g09_audio_format_unknown) else null)) {

        DropdownRow {
            M3DropdownField(
                label    = stringResource(R.string.settings_audio_codec),
                selected = codecOptions.find { it.key == resolvedCodec.value.cliKey }
                    ?: codecOptions.first(),
                options  = codecOptions,
                onOptionSelected = { actions.setAudioCodec(it.key) },
            )
            // Show the AAC recommendation if the user has issues.
            // LocalInspectionMode.current is true in Android Preview, it prevents a preview compilation error.
            if (showsAacAdvice) {
                HintExplanation(aacAdvice)
            }
            if (resolvedCodec.kind == AudioSettingResolver.Kind.UNKNOWN) HintExplanation(stringResource(R.string.g09_audio_format_unknown))
        }
        }

        val recommendedLabel = stringResource(R.string.general_recommended)

        // #74: mono (the file since v1.4.4) or stereo — each side on its own channel, at the stereo floor.
        // Here, beside codec and bit rate, because it changes both the file's shape and its size.
        val channelOptions = listOf(
            OptionItem(CHANNELS_MONO, "${stringResource(R.string.audio_channels_mono)} ($recommendedLabel)"),
            OptionItem(CHANNELS_STEREO, stringResource(R.string.audio_channels_stereo)),
        )
        WithInfo(stringResource(R.string.settings_audio_channels), stringResource(R.string.settings_audio_channels_info)) {
        DropdownRow {
            M3DropdownField(
                label    = stringResource(R.string.settings_audio_channels),
                selected = channelOptions.first { it.key == if (recordStereo) CHANNELS_STEREO else CHANNELS_MONO },
                options  = channelOptions,
                onOptionSelected = { actions.setRecordStereoEnabled(it.key == CHANNELS_STEREO) },
            )
        }
        }

        val bitrateOptions = AUDIO_BIT_RATE_OPTIONS
            .map { bps ->
                val kbpsLabel = stringResource(R.string.audio_bitrate_kbps, bps / 1000)
                // 24 kbps is the recommended sweet spot for voice — flag it right in the dropdown.
                val label = if (bps == RECOMMENDED_AUDIO_BIT_RATE) "$kbpsLabel ($recommendedLabel)" else kbpsLabel
                OptionItem(bps.toString(), label)
            }

        // A stored rate that is not in the list is shown as its own number, never as the first option (N2-023).
        val bitrateShown = if (bitrateOptions.any { it.key == savedBitRate.toString() }) bitrateOptions
            else StoredOption.withStored(bitrateOptions, savedBitRate.toString(), stringResource(R.string.audio_bitrate_kbps, savedBitRate / 1000))
        DropdownRow {
            M3DropdownField(
                label    = stringResource(R.string.settings_audio_bitrate),
                selected = StoredOption.selected(bitrateShown, savedBitRate.toString()),
                options  = bitrateShown,
                onOptionSelected = { actions.setAudioBitRate(it.key.toInt()) }
            )
        }
    }
}

/**
 * A radio-button group for choosing which contacts to ignore.
 * When "selected" is active, shows a text field and a "Pick Contacts" button.
 *
 * @param label           Label shown above the radio buttons.
 * @param selectedEnum     The currently active mode ("none", "all", or "selected").
 * @param selectedCount    The number of contacts currently selected
 * @param onSelected      Called with the new active mode when the user taps a radio button.
 * @param onSelectContacts Called when the user taps the "Select Contacts" button; opens the
 *                        [ContactSelectionDialog] via [ContactPickerViewModel].
 */
@Composable
internal fun IgnoreContactsOptions(
    label: String,
    selectedEnum: AppPreferences.IgnoreContactsMode,
    selectedCount: Int,
    onSelected: (AppPreferences.IgnoreContactsMode) -> Unit,
    onSelectContacts: () -> Unit
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            text  = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.secondary
        )
        Spacer(modifier = Modifier.height(8.dp))

        val enumEntries = AppPreferences.IgnoreContactsMode.entries
        // selectableGroup + selectable rows: TalkBack reads each choice as "Radio button, selected/not
        // selected, n of 4", and the whole row (circle and text) is one target and one stop.
        Column(modifier = Modifier.selectableGroup()) {
            enumEntries.forEach { ignoreContactMode ->
                val isSelected = selectedEnum == ignoreContactMode
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { onSelected(ignoreContactMode) },
                        )
                        .padding(vertical = 4.dp)
                ) {
                    // Display only; the row above owns the tap and the semantics. The minimum size keeps
                    // the 48dp slot the clickable button had, so the rows keep their height.
                    RadioButton(
                        selected = isSelected,
                        onClick = null,
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    )
                    Text(
                        text = when (ignoreContactMode) {
                            AppPreferences.IgnoreContactsMode.NONE -> stringResource(R.string.settings_ignore_contacts_none)
                            AppPreferences.IgnoreContactsMode.ALL -> stringResource(R.string.settings_ignore_contacts_all)
                            AppPreferences.IgnoreContactsMode.SELECTED   -> stringResource(R.string.settings_ignore_contacts_selected)
                            AppPreferences.IgnoreContactsMode.ONLY_SELECTED -> stringResource(R.string.settings_record_only_selected_contacts)
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        // Both list modes pick contacts; each mode keeps its own list (see IgnoreContactsMode.ONLY_SELECTED).
        val usesList = selectedEnum == AppPreferences.IgnoreContactsMode.SELECTED ||
            selectedEnum == AppPreferences.IgnoreContactsMode.ONLY_SELECTED
        if (selectedEnum == AppPreferences.IgnoreContactsMode.ONLY_SELECTED) {
            // Said plainly, because it is the opposite of every other choice here: a call that cannot be
            // matched — a withheld number — is not recorded automatically.
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.settings_record_only_selected_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (usesList) {
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick  = onSelectContacts,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.small
            ) { Text(stringResource(R.string.settings_select_contacts, selectedCount)) }
        }
    }
}

/**
 * Which apps' calls get recorded — one switch per installed app that could place a call.
 *
 * Every switch is ON by default. Underneath, only the apps switched OFF are stored: an allow-list
 * kept literally would start empty, and an empty allow-list means "record nothing", so every
 * existing user would silently stop recording app calls the moment they upgraded. See
 * [com.baba.callvault.data.voip.VoipAppPolicy].
 *
 * The list is loaded off the main thread. Enumerating installed packages with their permissions is
 * tens of milliseconds on a full phone, which is enough to stutter a screen that is opening.
 */
@Composable
internal fun VoipAppPicker(prefs: AppPreferences) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<CallingApp>?>(null) }
    var excluded by remember { mutableStateOf(prefs.getVoipExcludedPackages()) }
    var expanded by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // Re-read on coming back: a calling app installed while away should be in the list.
    val resumes = rememberResumeCount()
    LaunchedEffect(resumes) {
        apps = withContext(Dispatchers.IO) { VoipAppList.installedCallingApps(context) }
    }

    val loaded = apps
    SettingsToggleRow(
        label = stringResource(R.string.settings_voip_apps_label),
        description = when {
            loaded == null -> stringResource(R.string.settings_voip_apps_loading)
            excluded.isEmpty() -> stringResource(R.string.settings_voip_apps_all)
            // pluralStringResource, not stringResource: the English text used to read "app(s)",
            // which four translators copied verbatim and Polish and Russian could not express at all
            // — they need three and four forms respectively for the same sentence.
            else -> pluralStringResource(
                R.plurals.settings_voip_apps_some, excluded.size, excluded.size
            )
        },
        checked = expanded,
        enabled = loaded != null,
        onCheckedChange = { expanded = it },
        // Which apps are recorded: a value, not an explanation.
        keepDescriptionInline = true,
        infoExtra = stringResource(R.string.settings_voip_apps_hint),
    )

    AnimatedVisibility(
        visible = expanded && loaded != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
    ) {
        NestedGroup {
            SettingsExplanation(stringResource(R.string.settings_voip_apps_hint))
            loaded?.forEach { app ->
                SettingsToggleRow(
                    label = app.label,
                    checked = app.packageName !in excluded,
                    onCheckedChange = { record ->
                        excluded = VoipAppPolicy.withRecording(excluded, app.packageName, record)
                        prefs.setVoipExcludedPackages(excluded)
                        // G03-A (#433 comment 1): the user changed this app's switch, so its Home row and Keep off go.
                        scope.launch(Dispatchers.IO) {
                            com.baba.callvault.data.voip.SkippedAppCalls.onSwitchChanged(context, app.packageName)
                        }
                    }
                )
            }
        }
    }
}

private const val CHANNELS_MONO = "mono"
private const val CHANNELS_STEREO = "stereo"
