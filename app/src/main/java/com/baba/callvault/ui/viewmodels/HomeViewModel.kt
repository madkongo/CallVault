/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.data.trash.TrashUndo
import com.baba.callvault.services.playback.PlaybackSession
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.templates.UiLines
import com.baba.callvault.utils.safelog.Arg
import android.app.Application
import android.net.Uri
import android.os.SystemClock
import com.baba.callvault.server.RecorderConnection
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.R
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import android.os.Build
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.services.call.CallMonitorService
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.DrivePresenceWorker
import com.baba.callvault.data.calls.CallHistory
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.calls.PhoneCallReader
import com.baba.callvault.data.calls.SimLabels
import com.baba.callvault.integrations.adb.KeepPaired
import com.baba.callvault.integrations.adb.PairingLoss
import com.baba.callvault.integrations.adb.PairingProof
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.LibraryLabels
import com.baba.callvault.data.transcripts.RecordingSearch
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.TranscriptRepository
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.health.SetupFingerprint
import com.baba.callvault.data.health.SetupHealth
import com.baba.callvault.data.health.SetupHealthDeriver
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.data.RecordingState
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.onboarding.SetupItemsOff
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.system.health.MicPrivacy
import com.baba.callvault.services.recording.ReadinessNoticeText
import com.baba.callvault.services.recording.RecordingSwitch
import com.baba.callvault.data.health.Prerequisite
import com.baba.callvault.data.health.SetupPrerequisites
import com.baba.callvault.system.storage.RecordingFolderCheck
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.data.recordings.AudioImport
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.system.takePersistableFolderPermission
import com.baba.callvault.data.merge.MergeCandidates
import com.baba.callvault.data.merge.MergePhase
import com.baba.callvault.data.merge.MergeService
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.ui.common.PlaybackJump
import com.baba.callvault.integrations.adb.UsbDefaultConfig
import com.baba.callvault.integrations.adb.UsbDefaultMode
import com.baba.callvault.integrations.adb.UsbSetResult
import com.baba.callvault.system.updates.UpdateInstallWorker
import com.baba.callvault.system.updates.UpdateBannerState
import com.baba.callvault.system.updates.UpdateDownloadNetwork
import com.baba.callvault.system.updates.UpdateManager
import com.baba.callvault.system.updates.UpdateScheduler
import com.baba.callvault.system.updates.UpdateTap
import com.baba.callvault.system.updates.UpdateWait
import androidx.work.WorkManager
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.data.waveform.WaveformDrawWorker
import com.baba.callvault.transcription.TranscriptionEngine
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.baba.callvault.data.merge.MergeFailure

/**
 * The "Brain" of the [com.baba.callvault.ui.screens.HomeScreen].
 *
 * Owns two pieces of state observed by the Home UI:
 *  - [uiState]: the app [HomeStatus] (a non-blocking best-effort health check) plus the list of
 *    in-app [RecordingItem]s.
 *  - [playback]: delegated to [RecordingPlaybackController] for the inline player.
 *
 * Status detection is intentionally synchronous, cheap, and never launches the daemon (Home must
 * not block the UI thread or trigger ADB work). The recordings list is loaded off the main thread
 * via [RecordingsRepository].
 */
class HomeViewModel(application: Application) : AndroidViewModel(application) {


    private val appContext = application.applicationContext
    private val preferences = AppPreferences(appContext)

    /**
     * Inline-player controller; its state is exposed directly to the UI. It belongs to the process, not to this ViewModel
     * ([PlaybackSession], GitHub #96): pressing Home or leaving the screen no longer decides whether audio goes on.
     */
    val playbackController = PlaybackSession.controller

    /**
     * The best-effort app health status surfaced in the Home status card. The order of [HomeStatus]
     * declaration is the resolution order — the first matching condition wins.
     *
     * @param titleResId      Short status title.
     * @param suggestionResId One-line actionable suggestion.
     * @param isReady         Whether this is the "all good" state (drives the card's color/icon hint).
     */
    enum class HomeStatus(
        @param:StringRes val titleResId: Int,
        @param:StringRes val suggestionResId: Int,
        val isReady: Boolean = false
    ) {
        NO_FOLDER(R.string.home_status_no_folder_title, R.string.home_status_no_folder_suggestion),
        /**
         * A folder is set but measured as gone (review C98): deleted, its access revoked, its SD card removed. Calls
         * are kept inside CallVault meanwhile (review N5). Tapping opens Settings, where the folder is chosen.
         */
        FOLDER_UNAVAILABLE(R.string.recording_folder_gone_title, R.string.home_status_folder_gone_suggestion),
        NOT_PAIRED(R.string.home_status_not_paired_title, R.string.home_status_not_paired_suggestion),
        DEV_OPTIONS_OFF(R.string.home_status_dev_options_off_title, R.string.home_status_dev_options_off_suggestion),
        /** Android forgot CallVault's Wireless-debugging pairing (issue #43); tapping the card pairs again. */
        PAIRING_LOST(R.string.home_status_pairing_lost_title, R.string.home_status_pairing_lost_suggestion),
        UPDATE_REGRANT_NEEDED(R.string.home_status_update_regrant_title, R.string.home_status_update_regrant_suggestion),
        SHIZUKU_NOT_READY(R.string.home_status_shizuku_title, R.string.home_status_shizuku_suggestion),
        /** Shizuku did not answer in time (BabApps #505): unknown, so no "stopped" and no "start it"; a warning, not an error. */
        SHIZUKU_NOT_ANSWERING(R.string.home_status_shizuku_title, R.string.g505_shizuku_not_answering),
        /**
         * The recorder is down, there is no Wi-Fi and "Keep recording off Wi-Fi" is off, so nothing can start
         * it (BabApps item 115). Named causes outrank the generic [RECOVERY_STUCK]. Tapping opens Settings.
         */
        NEEDS_WIFI(R.string.home_status_needs_wifi_title, R.string.home_status_needs_wifi_suggestion),
        NEEDS_WIFI_RESTARTED(R.string.readiness_restart_title, R.string.readiness_wifi_card_body), NEEDS_WIFI_UNTIL(R.string.readiness_until_wifi_title, R.string.readiness_wifi_card_body), // #554 S-6/S-7: offline on, so never "turn on Keep recording off Wi-Fi"
        /**
         * An update left the old recorder running and the hand-over to the new one gave up or is unsupported by it (W5 G04-D2 §2.12): without
         * Wi-Fi nothing else can restart it, so calls are not recorded until Wi-Fi is on. Cleared as soon as a recorder is held.
         */
        HANDOVER_NEEDS_WIFI(R.string.home_status_handover_wifi_title, R.string.home_status_handover_wifi_suggestion),
        /**
         * The recorder is down because the user switched Wireless debugging off and nothing else can restart it
         * (review C97). Same words as the notification, so the card and the notification say one thing.
         */
        WD_OFF_BY_USER(R.string.notif_readiness_down_title, R.string.notif_readiness_wd_off_by_user_text),
        /** [WD_OFF_BY_USER] while nothing proves who switched it off (BabApps #434): the words ask, they do not say "you turned it off". */
        WD_OFF_ASKING(R.string.notif_readiness_down_title, R.string.notif_readiness_wd_off_asking_text),
        /** [WD_OFF_BY_USER] while USB debugging is already on: the advice must not be "turn on USB debugging". */
        WD_OFF_BY_USER_USB_ON(R.string.notif_readiness_down_title, R.string.notif_readiness_wd_off_by_user_usb_on_text),
        /**
         * Samsung Auto Blocker is turning USB and Wireless debugging off, so nothing can record (BabApps #418). Same words as
         * the notification; tapping opens Samsung's Auto Blocker screen.
         */
        AUTO_BLOCKER(R.string.notif_autoblocker_title, R.string.notif_autoblocker_text),
        /** [AUTO_BLOCKER] where the key could not be read: worded as what CallVault sees, not as a fact. */
        AUTO_BLOCKER_MAYBE(R.string.notif_autoblocker_maybe_title, R.string.notif_autoblocker_maybe_text),
        /** The quick-settings Microphone access toggle is off: the microphone is switched off for apps (BabApps #409). */
        MIC_OFF(R.string.home_status_mic_off_title, R.string.home_status_mic_off_suggestion),
        /**
         * The Phone permission was taken away after setup, with phone-call recording on and recording ACTIVE (N2-020, G08-A1): CallVault cannot see
         * phone calls. Red. The words are the notification's own ([ReadinessNoticeText]), so 4720 and this card say one sentence.
         */
        PHONE_PERMISSION_OFF(
            ReadinessNoticeText.title(ReadinessNotice.PHONE_PERMISSION_OFF),
            ReadinessNoticeText.text(ReadinessNotice.PHONE_PERMISSION_OFF),
        ),
        /**
         * Android refused to start the recording service for a call (review N26): the phone is not exempt from battery
         * optimisation and nothing else lets the app start it from the background. Tapping asks for the exemption.
         */
        BATTERY_EXEMPTION_NEEDED(R.string.home_status_battery_title, R.string.home_status_battery_suggestion),
        /** Before any call has failed: nothing keeps the app allowed to start the recorder from the background (Q53). A warning, not an error. */
        BATTERY_EXEMPTION_ADVISED(R.string.home_status_battery_title, R.string.home_status_battery_advised_suggestion),
        RECOVERY_STUCK(R.string.home_status_recovery_stuck_title, R.string.home_status_recovery_stuck_suggestion),
        /** The notice's "tap Allow" cause (#244), in the notification's words; tapping opens Wireless debugging. */
        WIFI_ALLOW_PROMPT(R.string.readiness_allow_wifi_title, R.string.readiness_allow_wifi_card_body),
        /** Both debugging switches off and no grant to turn one on (#244); tapping opens Developer options. */
        NO_DEBUGGING(R.string.notif_readiness_down_title, R.string.notif_readiness_no_debugging_text),
        /** Shizuku runs but never started the recorder (N2-073, G07-B §3.2); tapping opens Settings (the mode). */
        SHIZUKU_NO_BIND(R.string.notif_readiness_down_title, R.string.notif_readiness_shizuku_no_bind_text),
        /** Shizuku runs but the phone keeps stopping the recorder (N2-073); tapping opens Settings (the mode). */
        SHIZUKU_KILLED(R.string.notif_readiness_down_title, R.string.notif_readiness_shizuku_killed_text),
        /**
         * G04-E (#124), "only during calls", between calls with no Wi-Fi: a call now is NOT recorded (nothing can arm off Wi-Fi). Never Ready.
         * The notification's own words; Warning-style card, nothing for the user to fix but join Wi-Fi.
         */
        ARMED_NO_WIFI(R.string.notif_readiness_down_title, R.string.g04e_notif_armed_no_wifi_text),
        /** G04-E: this Wi-Fi is being judged (the probe runs with no call up), so a call right now is not armed yet. Neutral, like STARTING. */
        ARMED_CHECKING(R.string.notif_readiness_starting_title, R.string.g04e_notif_armed_checking_text),
        /** G04-E: this Wi-Fi refused Wireless debugging, so a call here is not recorded until "Always allow"; tapping opens Wireless debugging. */
        ARMED_NEEDS_ALLOW(R.string.notif_readiness_down_title, R.string.g04e_notif_armed_allow_text),
        /** G04-E: this Wi-Fi's identity cannot be read, so it can never be judged and a call here may not be recorded. */
        ARMED_NETWORK_UNREADABLE(R.string.notif_readiness_down_title, R.string.g04e_notif_armed_unreadable_text),
        /** No named cause, but the recorder-down alert is up (#244): the alert's own generic words, never Ready. */
        RECORDER_DOWN(R.string.notif_health_down_title, R.string.notif_health_down_generic_text),
        /** The user turned recording off (master switch). Daemon is torn down until they turn it back on. */
        STOPPED(R.string.home_status_stopped_title, R.string.home_status_stopped_suggestion),
        /**
         * Recording was just turned on and the recorder has not finished warming up. Only shown when the
         * warm-up runs past the grace ([STARTING_GRACE_MS]); a fast warm-up (~1s) goes straight to READY,
         * so this never flashes for the common case. Reuses the keep-alive notification's own wording.
         */
        STARTING(R.string.notif_readiness_starting_title, R.string.notif_readiness_starting_text),
        /**
         * A call is being recorded right now (UI-1): Home used to keep saying "Ready to record". Reuses the recording
         * notification's own wording. Shown only while the engine (or the app-call recorder) really is recording, so
         * a recorder that is down or any other warning is never hidden behind it.
         */
        RECORDING(R.string.recording_notification_title, R.string.recording_notification_recording),
        /** The same call, paused: "Recording paused." / "Paused. Nothing is being saved right now." (existing strings). */
        RECORDING_PAUSED(R.string.recording_toast_paused, R.string.voip_recording_paused),
        READY(R.string.home_status_ready_title, R.string.home_status_ready_suggestion, isReady = true)
    }

    /**
     * Source filter for the recordings list.
     *
     *  - [ALL]:   every recording, regardless of where it lives.
     *  - [LOCAL]: recordings present locally (source LOCAL or BOTH).
     *  - [DRIVE]: recordings present on Drive (source DRIVE or BOTH).
     */
    enum class SourceFilter { ALL, LOCAL, DRIVE }

    /**
     * Call-direction filter for the recordings list.
     *
     *  - [ALL]:      every recording (default).
     *  - [INCOMING]: only INCOMING recordings.
     *  - [OUTGOING]: only OUTGOING recordings.
     */
    enum class DirectionFilter { ALL, INCOMING, OUTGOING }

    /**
     * How the recordings list is ordered (#27: mirror176 asked for sorting, not just filtering).
     *
     *  - [NEWEST]:  most recent call first (the default, the repository's own order).
     *  - [OLDEST]:  oldest call first.
     *  - [NAME]:    by who the call was with, A→Z (contact, else the number/name slot).
     *  - [LONGEST]: longest call first; calls of unknown length sort last.
     */
    enum class RecordingSort { NEWEST, OLDEST, NAME, LONGEST }

    /**
     * The post-update note, listing the last few releases together.
     *
     * Per-release rather than per-feature: someone who skips a couple of updates should still learn
     * what changed, instead of meeting one feature and never hearing about the others. Shown once per
     * version, so it never recurs on a later launch of the same build.
     */
    object WhatsNewNote

    /**
     * Aggregate UI state for Home.
     *
     * Four independent filter facets — [sourceFilter], [directionFilter], [contactQuery] and
     * [dateFilter] — each default to "All" and combine with AND. The result is always sorted
     * newest-first (the repository's order is preserved).
     *
     * @param status          The current app health status.
     * @param recordings      The full merged, newest-first recordings list (unfiltered source of truth).
     * @param isLoading       Whether a recordings reload is in flight.
     * @param hasLoaded       Whether the list has finished loading at least once. Distinct from
     *   [isLoading]: an empty list means "there are none" only once this is true, and before then the
     *   honest answer is "not known yet" — which is not the same message.
     * @param sourceFilter    The active storage-source facet.
     * @param directionFilter The active call-direction facet.
     * @param contactQuery    What is typed in the search line; empty for "all contacts".
     * @param dateFilter      The selected day key, or null for "all dates".
     */
    data class HomeUiState(
        val status: HomeStatus = HomeStatus.READY,
        /** Calls kept inside CallVault while the recording folder was not usable, and their size (review N5). */
        val waitingCalls: Int = 0,
        val waitingBytes: Long = 0L,
        val recordings: List<RecordingItem> = emptyList(),
        /**
         * The transcribe-only imports on the device, newest-first, kept OUT of [recordings].
         *
         * A file shared with "Transcribe only" is not a recording and the user said so: it is audio
         * borrowed until its words exist. Splitting it off here, once, is what keeps it out of the
         * list, the facets, the selection, the merge candidates and the hub's count without any of
         * them having to remember — each of those reads [recordings] and [recordings] no longer has
         * it. What still needs it — the Transcripts page's join, the transcription dialogs' length
         * and estimate, the player — asks for both lists explicitly.
         *
         * Almost always empty: one exists only between a share and the end of its transcription.
         */
        val transcribeOnly: List<RecordingItem> = emptyList(),
        val isLoading: Boolean = false,
        val hasLoaded: Boolean = false,
        val sourceFilter: SourceFilter = SourceFilter.ALL,
        val directionFilter: DirectionFilter = DirectionFilter.ALL,
        val contactQuery: String = "",
        val dateFilter: String? = null,
        /** The selected tag, or null for "all tags". */
        val tagFilter: String? = null,
        /** True when the list is narrowed to starred recordings only. */
        val favouritesOnly: Boolean = false,
        /** The [com.baba.callvault.data.recordings.CallOrigin.key] the list is narrowed to (G11-B, #428 part 4), or null for every origin. */
        val appFilter: String? = null,
        /** How the filtered list is ordered; see [RecordingSort]. */
        val sortOrder: RecordingSort = RecordingSort.NEWEST,
        /** True while the Recordings page shows "All calls" (the call log lined up with recordings). */
        val callsView: Boolean = false,
        /** The "All calls" filter chip. */
        val callFilter: CallHistory.Filter = CallHistory.Filter.ALL,
        /** The system call log, newest first; loaded only while [callsView] is on. */
        val phoneCalls: List<PhoneCall> = emptyList(),
        /** The opt-in SIM label of each call in [phoneCalls], by its start time. */
        val callSimLabels: Map<Long, String> = emptyMap(),
        /** True once the call log has been read for [callsView]. */
        val callsLoaded: Boolean = false,
        /**
         * The starred recordings, by display name.
         *
         * In the state for the same reason [tagsByRecording] is: it keeps [filteredRecordings] a
         * pure function of state rather than something that has to await a query mid-draw.
         */
        val favourites: Set<String> = emptySet(),
        /**
         * Which tags each recording carries.
         *
         * Held here rather than queried per tag so [filteredRecordings] stays a pure function of
         * state, exactly like the contact and date facets beside it.
         */
        val tagsByRecording: Map<String, Set<String>> = emptyMap(),
        /**
         * What the summary and transcript indexes found for [contactQuery], by display name; empty
         * for a blank query. Filled a moment after typing (see [setContactQuery]), so the list
         * first narrows by name and tag and then gains the content hits.
         */
        val contentHits: Map<String, RecordingSearch.ContentHit> = emptyMap(),
        /** Release tag of a known-newer version (drives the update banner), or null. */
        val availableUpdateTag: String? = null,
        /**
         * Which backend serves the recorder. In the state rather than read where it is drawn, so it
         * updates the moment the preference changes — the card previously kept whatever mode it first
         * composed with, because switching happens on another screen in the same activity and no
         * lifecycle event ever fires on the way back.
         */
        val privilegedMode: PrivilegedMode = PrivilegedMode.STANDALONE,
        /** True while the one-time "Stay paired for good?" question is open (see [KeepPaired]). */
        val askKeepPaired: Boolean = false,
        /** True after "Stay paired" could not be applied; shown to the user once. */
        val keepPairedFailed: Boolean = false,
        /** True while the banner's Update action is downloading/dispatching the install. */
        val isUpdateInstalling: Boolean = false,
        /**
         * The version to show the one-time "update available" popup for, or null. Distinct from
         * [availableUpdateTag] (which drives the always-present banner): this is set only until the popup
         * has been shown once for that version — see [markUpdatePopupSeen].
         */
        val updatePopupTag: String? = null,
        /** Download percentage (0-100) while installing, or -1 before the download reports. */
        val updateProgressPercent: Int = -1,
        /** What the queued install job waits for (W3-G17 3.4), so the banner says it instead of "Downloading 0%". */
        val updateWait: UpdateWait = UpdateWait.NONE,
        /** True when the whole APK is already in the cache: the banner says "Downloaded" and one tap installs. */
        val updateDownloaded: Boolean = false,
        /** The mobile-data question while it is open, or null. Held here so it survives a rotation. */
        val updateAsk: UpdateTap.Ask? = null,
        /** Version name to show a dismissable "updated successfully" banner for, or null. */
        val updatedToVersion: String? = null,
        /** Time of a user stop (Active apps -> Stop) the Home card is still telling about, or null (BabApps item 115). */
        val stoppedByUserAtMillis: Long? = null,
        /** True when the post-update release note is due (shown once per version). */
        val showWhatsNew: Boolean = false,
        /** True when the USB default is a data mode → locking the screen mid-call can stop recording. */
        val usbScreenLockRisk: Boolean = false,
        /** What the phone can do to stop calls being recorded, in priority order (R5); shown on the status card only when it would say ready. */
        val riskReasons: List<com.baba.callvault.system.health.RiskReason> = emptyList(),
        /** Reasons in [riskReasons] that were posted and could not be re-read just now (G12-A3). */
        val riskUnchecked: Set<com.baba.callvault.system.health.RiskReason> = emptySet(),
        /** The amber cards for a Call log or Contacts permission taken away after setup, not yet dismissed (G08-B, N2-075). */
        val optionalCards: List<com.baba.callvault.onboarding.OptionalPermissionCards.Card> = emptyList(),
        /** True while the one-tap "set USB to Charging only" fix is running. */
        val usbFixInProgress: Boolean = false,
        /** The one-tap USB fix was declined because a recording is live — see [setUsbChargingOnly]. */
        val usbFixBlockedByRecording: Boolean = false,
        /** Uris of recordings currently being deleted — drives an inline spinner on their row. */
        val deletingUris: Set<Uri> = emptySet(),
        /** What real calls have proved about this setup — drives the status card's second line. */
        val setupHealth: SetupHealth = SetupHealth.Unverified,
        /** How many unobserved calls the gap sweep could not check (ambiguous, before its history, or waiting on a read); 0 shows nothing (G12-A2). */
        val uncheckedCalls: Int = 0,
        /** True while a chosen file is being copied into the recordings folder and checked. */
        val isImporting: Boolean = false,
        /**
         * The name an import landed under, waiting to be shown to the user, or null.
         *
         * State rather than a callback because the work runs in this ViewModel's scope and must
         * survive the rotation that would cancel a screen-scoped job half way through a copy. The
         * screen clears it with [importShown] once it has acted on it.
         */
        val importedName: String? = null,
        /** Why the last import was refused, or null. Cleared by [importRefusalSeen]. */
        val importRefusal: AudioImport.Reason? = null,
    ) {
        /**
         * Whether any chip filter (not the search line) is narrowing the list. The list itself, its empty card, the dates and tags on offer,
         * the suggestions and the "All calls" rows are no longer derived here on read: [HomeListing] builds them off the main thread.
         */
        val hasActiveFilters: Boolean
            get() = sourceFilter != SourceFilter.ALL || directionFilter != DirectionFilter.ALL ||
                dateFilter != null || tagFilter != null || favouritesOnly || appFilter != null
    }

    // Shizuku mode starts on the neutral STARTING, never on READY: nothing has been checked yet (BabApps #505 r3).
    private val _uiState = MutableStateFlow(HomeUiState(status = if (AppPreferences(appContext).getPrivilegedMode().needsShizuku) HomeStatus.STARTING else HomeStatus.READY))

    /** Observable Home UI state (status + recordings). */
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    /** The per-recording keys of the last list, published whole and swapped whole (G11 §3.1); only [listing]'s builds touch it. */
    private val keysCache = RecordingKeysCache()

    /** The recordings whose page (or "Share a part") draws their waveform now. Held here, so a rotation does not look like leaving. */
    private var pageDrawNames: Set<String> = emptySet()

    /**
     * Home's list, empty card, filter options and "All calls" rows as one immutable value, derived off the main thread (N2-126).
     * [HomeListing.LOADING] until the first build, so the first, most expensive build never shows "no recordings yet". A newer
     * input cancels the build in flight ([mapLatest]), which stops within one chunk of rows.
     */
    @Volatile private var lastListing: HomeListing = HomeListing.LOADING

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val listing: StateFlow<HomeListing> = combine(_uiState, com.baba.callvault.data.recordings.CatalogSeed.seeding) { state, seeding ->
        ListingInputs.of(state, seeding, com.baba.callvault.utils.NumberDataWarmup.cachedRegion())
    }
        .distinctUntilChanged()
        .mapLatest { inputs ->
            HomeListing.buildKeeping(lastListing, note = { line -> CallEndLog.record(appContext, line) }) {
                withContext(Dispatchers.Default) { buildListing(inputs) }
            }.also { lastListing = it }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, HomeListing.LOADING)

    /** Off the main thread. The number library is touched only when the line holds a number, so a name search never builds it. */
    private suspend fun buildListing(inputs: ListingInputs): HomeListing {
        ListingFaultProbe.check(inputs)
        val util = if (com.baba.callvault.data.search.NumberSearch.isNumberQuery(inputs.contactQuery.trim())) {
            com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.utils.PhoneNumberManager.getInstance(appContext).phoneUtil }.getOrNull()
        } else null
        return HomeListing.build(
            inputs = inputs,
            keys = keysCache.keysFor(inputs.recordings),
            search = com.baba.callvault.data.search.NumberSearch.contextFor(util, inputs.region),
            note = { line -> CallEndLog.record(appContext, line) },
        )
    }

    /** The remembered app filter, read once on IO (G11 §3.4); the first list pass waits for it so the filter is there with the first list. */
    private val rememberedAppFilter = viewModelScope.async(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { preferences.getHomeAppFilter() }.getOrNull() }
    private var rememberedAppFilterApplied = false

    /**
     * A Loaded, settled listing that reports a date or an app that no longer exists clears that filter, so the user is never stuck on an
     * empty, un-clearable list (the check used to run per recording on the main thread). Only the exact filter reported is cleared: a
     * newer choice made meanwhile stays.
     */
    private fun observeListingFilters() {
        viewModelScope.launch {
            listing.collect { built ->
                built.invalidDateFilter?.let { bad -> _uiState.update { if (it.dateFilter == bad) it.copy(dateFilter = null) else it } }
                built.invalidAppFilter?.let { bad ->
                    var cleared = false
                    _uiState.update { if (it.appFilter == bad) { cleared = true; it.copy(appFilter = null) } else it }
                    if (cleared) {
                        withContext(Dispatchers.IO) {
                            com.baba.callvault.utils.runCatchingSuspend { preferences.setHomeAppFilter(null) }
                            CallEndLog.record(appContext, SafeLine.of(UiLines.HOME_APP_FILTER_CLEARED))
                        }
                    }
                }
            }
        }
    }

    /**
     * What the last delete could not remove (a copy the provider refused), or null when it was complete (N2-064, BabApps
     * #431). The recording, its transcript, notes and star are kept while a copy survives; the screen says which copy and
     * offers Retry.
     */
    private val _deleteOutcome = MutableStateFlow<RecordingDeleter.DeleteOutcome?>(null)
    val deleteOutcome: StateFlow<RecordingDeleter.DeleteOutcome?> = _deleteOutcome.asStateFlow()

    /** Convenience pass-through of the inline player's state for the UI. */
    val playback: StateFlow<RecordingPlaybackController.PlaybackState> = playbackController.state

    /**
     * Reacts to the available-update tag being written by a background worker, so the update banner
     * appears/disappears the instant an update is found or cleared — not only on the next screen
     * resume. Registered for the ViewModel's lifetime; removed in [onCleared].
     */
    /** See [reloadHealthQuietly]. Held here because SharedPreferences keeps its listeners only weakly. */
    private var healthListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    private val prefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AppPreferences.AVAILABLE_UPDATE_TAG_KEY) {
                _uiState.update { it.copy(availableUpdateTag = preferences.getAvailableUpdateTag(), updatePopupTag = updatePopupTag()) }
                viewModelScope.launch { val downloaded = readUpdateDownloaded(); _uiState.update { it.copy(updateDownloaded = downloaded) } }
            }
            if (key == AppPreferences.PRIVILEGED_MODE_KEY) {
                _uiState.update { it.copy(privilegedMode = preferences.getPrivilegedMode()) }
            }
            // The pairing is lost or restored by the recorder launcher and the pairing service, never by this
            // screen — so without this the "Pairing expired" card waited for the next resume to appear, and
            // stayed up after a successful re-pair (seen on the OP9, 2026-09-29).
            if (key == AppPreferences.PAIRING_REFUSALS_KEY) {
                viewModelScope.launch { recomputeStatus() }
            }
        }

    // Declared above init on purpose: Kotlin runs property initializers and init blocks in text order, so a
    // property declared below init is re-initialised after init has already used it (refresh() sets
    // watchingCatalog and listJob from init). The C24 Wi-Fi flow crashed Home this way (2026-11-19).
    /** The last uri whose playback ERROR we handled, so we prune it at most once per failure. */
    private var lastHandledErrorUri: Uri? = null
    /**
     * The list reload. Guarded because [refresh] runs on every
     * ON_RESUME, so opening the app, leaving it and coming back used to stack several full passes over
     * the whole library, each competing with the others for the same disk and the same media codecs.
     * A pass already running is left to finish — it is reading the same rows this call would.
     */
    private var listJob: Job? = null
    private var listReloadPending = false
    private val quietReloadGate = QuietReloadGate()
    private var watchingCatalog = false
    private val _isPullRefreshing = MutableStateFlow(false)
    /** N26: the proactive battery-exemption ask is written to the always-on log once per process. */
    @Volatile private var batteryAskLogged = false

    /** True while a pull-to-refresh is running, for the indicator at the top of the page. */
    val isPullRefreshing: StateFlow<Boolean> = _isPullRefreshing.asStateFlow()
    private var contentSearchJob: Job? = null

    /**
     * [SystemClock.elapsedRealtime] when recording was last turned on, or 0 if it was turned off. Drives
     * the grace-gated [HomeStatus.STARTING]: the card only admits a warm-up once it has run past the grace.
     */
    @Volatile private var recordingTurnedOnAt: Long = 0L
    /** Numbers each status recompute as it starts; only the newest publishes (an older, slower result is dropped). */
    private val statusTicket = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var statusEvidence = false
    /** The stop-card reload and its dismissal are one race: a dismissal invalidates a reload that is still reading (G07-D). */
    private val stopCardLatest = LatestOnly<Long?> { at -> _uiState.update { it.copy(stoppedByUserAtMillis = at) } }

    private val trashDeletes = HomeTrashDeletes()
    val trashSnack: StateFlow<TrashSnack?> = trashDeletes.snack

    init {
        viewModelScope.launch(Dispatchers.IO) { PairingProof.cancelPairingNotice(appContext) } // a pairing result has no use once Home is open (N2-130)
        detectJustUpdated()
        refresh()
        observeInstallWork()
        observePlaybackErrors()
        observeTags()
        observeFavourites()
        observeListingFilters()
        preferences.registerChangeListener(prefsListener)
        observeRecoveryState()
        observeReadiness()
        healthListener = SetupHealthStore(appContext).registerCardListener { reloadHealthQuietly() }
    }

    /**
     * Review C24: "Needs Wi-Fi to record" is decided from whether the recorder is connected and whether there is
     * Wi-Fi, and both change while Home is open. Recomputed on either, not only on the next resume.
     * [WifiChanges] registers only while collected here and unregisters with [viewModelScope].
     * The stored recording-folder answer too, whatever stored it (review C98, OnePlus 9 Pro 2026-11-20): a re-check
     * that confirms the folder gone turns Home red, and one that finds it usable again turns it green, at once.
     */
    private fun observeReadiness() {
        val wifiChanges = WifiChanges.of(appContext.getSystemService(android.net.ConnectivityManager::class.java))
        // A 4716 alert left by an earlier process sets the down state again (G07-B r2 L2); off main, the flow recomputes.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.baba.callvault.services.recording.RecorderDownState.seedFromActiveNotifications(appContext) // never throws: the read is guarded inside
        }
        viewModelScope.launch {
            ReadinessRecompute.triggers(
                RecorderConnection.connected, wifiChanges, RecordingFolderCheck.changes, SharedStatusNotice.liveFlow,
                downAlert = com.baba.callvault.services.recording.RecorderDownState.alertedFlow,
            ).collect {
                // Off the main thread: the checks read Shizuku's binder (BabApps #505: a stopped server froze the app here).
                recomputeStatus()
            }
        }
    }

    /**
     * Keeps the status card's second line in step with facts written in the background — a cut-off call
     * rescued minutes after the app opened replaces "was not recorded" (backlog #4). Derive only: running the
     * sweep here would write to the same store from inside its own change listener.
     */
    private fun reloadHealthQuietly() {
        viewModelScope.launch {
            val health = withContext(Dispatchers.IO) {
                runCatching { SetupHealthDeriver.derive(SetupHealthStore(appContext).read(), SetupFingerprint.of(preferences)) }
                    .getOrNull()
            } ?: return@launch
            _uiState.update { it.copy(setupHealth = health) }
        }
    }

    /**
     * Follows "Recording is down" live. The status was only recomputed on resume, so after a re-pair —
     * which brings the recorder back seconds after Home last looked — the card stayed on "Recording is down"
     * while recording worked (OP9, 2026-09-29).
     */
    private fun observeRecoveryState() {
        viewModelScope.launch {
            kotlinx.coroutines.flow.merge(
                DaemonKeepAliveService.stuckRecovery.stuckState.drop(1),
                DaemonKeepAliveService.shizukuRecovery.stuckState.drop(1),
            ).collect {
                recomputeStatus()
            }
        }
    }

    /**
     * When a recording fails to play, verify the file still exists; if it was deleted OUTSIDE the app
     * (e.g. removed directly in Google Drive, or a device file cleaned up externally), prune the now-stale
     * catalog entry and refresh so the dead row disappears instead of lingering with a "couldn't play"
     * error. Only prunes on a CONFIRMED-missing file — a transient/network error (exists() throws) leaves
     * the entry untouched, so a valid recording is never removed by a hiccup.
     */
    /**
     * Keeps the tag facet in step with the database.
     *
     * A tag applied on the playback screen has to reach the Home filter row without a reload, and
     * removing the last recording carrying a tag has to take that tag out of the row — otherwise the
     * row offers a filter that can only ever produce an empty list.
     */
    private fun observeTags() {
        viewModelScope.launch {
            TagRepository.assignments(appContext).collect { assignments ->
                _uiState.update { state ->
                    state.copy(
                        tagsByRecording = assignments,
                        // Drop a filter whose tag has just stopped existing. Without this, deleting
                        // the last recording carrying it leaves the list filtered to nothing with no
                        // chip selected to explain why.
                        tagFilter = state.tagFilter?.takeIf { tag ->
                            assignments.values.any { tag in it }
                        }
                    )
                }
            }
        }
    }

    /**
     * Keeps the starred set live, so a star applied on the playback screen reaches the Home filter
     * without a reload — the same contract [observeTags] has.
     */
    private fun observeFavourites() {
        viewModelScope.launch {
            FavouriteRepository.all(appContext).collect { names ->
                _uiState.update { state ->
                    state.copy(
                        favourites = names.toSet(),
                        // Unstarring the last one must also drop the filter. Otherwise the list sits
                        // empty with a chip selected that no longer has anything behind it.
                        favouritesOnly = state.favouritesOnly && names.isNotEmpty()
                    )
                }
            }
        }
    }

    private fun observePlaybackErrors() {
        viewModelScope.launch {
            playbackController.state.collect { state ->
                val uri = state.activeUri
                if (state.phase == RecordingPlaybackController.Phase.ERROR && uri != null) {
                    if (uri != lastHandledErrorUri) {
                        lastHandledErrorUri = uri
                        pruneIfMissing(uri)
                    }
                } else {
                    lastHandledErrorUri = null // a fresh play — re-arm handling for a later failure
                }
            }
        }
    }

    private fun pruneIfMissing(uri: Uri) {
        viewModelScope.launch {
            // Two proofs, never "exists() said false": that is also its answer for a lost folder grant, a removed
            // SD card or an offline Drive copy, and forgetting the row deletes its transcript, notes and star (C5).
            val missing = DeviceFolderRescan.isProvenMissingDeviceCopy(appContext, uri)
            if (missing) {
                // Through the rescan, not a plain forget: the file may only have been renamed in a file manager, and the
                // rescan re-links a renamed call with its transcript and notes before it forgets anything (C100).
                AppLogger.i("CV:HomeViewModel", SafeLine.of(UiLines.HOME_RECORDING_GONE).render())
                DeviceFolderRescan.run(appContext)
                refresh()
            }
        }
    }

    /**
     * Detects that an update just landed by comparing the running [BuildConfig.VERSION_CODE] against
     * the versionCode seen on the previous launch. On a version bump (not a fresh install), records
     * the new version name so the Home screen shows a dismissable "updated successfully" banner. This
     * catches ALL updates — via CallVault's own updater or a manual sideload — not just ones that
     * fire [android.content.Intent.ACTION_MY_PACKAGE_REPLACED].
     */
    private fun detectJustUpdated() {
        val current = com.baba.callvault.BuildConfig.VERSION_CODE
        val lastSeen = preferences.getLastSeenVersionCode()
        if (lastSeen != 0 && current > lastSeen) {
            preferences.setUpdateSuccessBannerVersion(com.baba.callvault.BuildConfig.VERSION_NAME)
        }
        if (lastSeen != current) preferences.setLastSeenVersionCode(current)
    }

    /**
     * One-tap fix for the reliability advisory: sets the Default USB Configuration to "Charging only"
     * over the embedded shell, so locking the screen mid-call no longer kills the recorder. Re-derives
     * the risk flag afterwards so the advisory clears on success.
     */
    fun setUsbChargingOnly() {
        if (_uiState.value.usbFixInProgress) return
        _uiState.update { it.copy(usbFixInProgress = true, usbFixBlockedByRecording = false) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                UsbDefaultConfig.setViaShell(appContext, UsbDefaultMode.CHARGING)
            }
            _uiState.update {
                it.copy(
                    usbFixInProgress = false,
                    // Applying it restarts adbd, which would end a recording in progress. Saying so
                    // beats a tap that visibly does nothing — the card would otherwise just stay put.
                    usbFixBlockedByRecording = result == UsbSetResult.BUSY_RECORDING,
                    usbScreenLockRisk = UsbDefaultConfig.isScreenLockRisk(appContext),
                )
            }
        }
    }

    /** Opens the one-time "Stay paired for good?" question when [KeepPaired.shouldAsk] says so. Never while it is open. */
    private fun evaluateKeepPairedAsk() {
        if (_uiState.value.askKeepPaired) return
        viewModelScope.launch {
            val ask = withContext(Dispatchers.IO) { runCatching { KeepPaired.shouldAsk(appContext) }.getOrDefault(false) }
            if (ask) _uiState.update { it.copy(askKeepPaired = true) }
        }
    }

    /** The dialog is on screen now (it may have waited for another dialog to close). */
    fun keepPairedShown() {
        KeepPaired.logAsked()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                KeepPaired.clearOfferRequest(appContext)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.baba.callvault.utils.AppLogger.w("CV:Home", "The Stay-paired request could not be cleared (${e.javaClass.simpleName})")
            }
        }
    }

    /** Back or a tap outside: no answer, so the question is asked again, but not before the next app start. */
    fun dismissKeepPaired() {
        _uiState.update { it.copy(askKeepPaired = false) }
        KeepPaired.logDismissedWithoutAnswer()
    }

    fun keepPairedFailureSeen() = _uiState.update { it.copy(keepPairedFailed = false) }

    /** "Stay paired": switches Android's 7-day pairing limit off, after remembering its value. */
    fun answerStayPaired() {
        _uiState.update { it.copy(askKeepPaired = false) }
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                KeepPaired.stayPaired(KeepPaired.systemLimit(appContext), KeepPaired.memory(appContext))
            }
            val failed = outcome != KeepPaired.Outcome.DONE && outcome != KeepPaired.Outcome.ALREADY_OFF
            if (failed) _uiState.update { it.copy(keepPairedFailed = true) }
        }
    }

    /** "Keep the limit": remembers the answer and never asks again. */
    fun answerKeepLimit() {
        _uiState.update { it.copy(askKeepPaired = false) }
        KeepPaired.keepLimit(KeepPaired.memory(appContext))
    }

    /**
     * Looks at the optional permissions again (G08-B, design W3-G08 §3.3). Off the main thread: the permission reads and the dismissal store's
     * commit. Whatever cannot be read shows no card.
     */
    private fun reloadOptionalCards() {
        viewModelScope.launch {
            val cards = withContext(Dispatchers.IO) {
                try {
                    com.baba.callvault.onboarding.OptionalPermissionCards.cards(appContext)
                } catch (e: RuntimeException) {
                    com.baba.callvault.onboarding.SetupItemsOff.tellDismissalsUnreadable(appContext, e)
                    emptyList()
                }
            }
            _uiState.update { it.copy(optionalCards = cards) }
        }
    }

    /**
     * The "you stopped CallVault" card (item 115). Off the main thread: it reads the system's exit history over binder,
     * looks packages up and loads the exit-event prefs (G07-D repair r1). The card shows once the read is back.
     */
    private fun reloadStoppedByUserCard() {
        viewModelScope.launch {
            val token = stopCardLatest.start()
            val at = withContext(Dispatchers.IO) { com.baba.callvault.system.health.UserStopNotice.cardStopAt(appContext) }
            stopCardLatest.finish(token, at)
        }
    }

    /** "Don't ask again" on an optional card: stored per item, and the card goes at once. A failed write shows it again at the next look. */
    fun dismissOptionalCard(item: com.baba.callvault.onboarding.SetupItem) {
        _uiState.update { state -> state.copy(optionalCards = state.optionalCards.filterNot { it.item == item }) }
        viewModelScope.launch(Dispatchers.IO) {
            com.baba.callvault.onboarding.OptionalPermissionCards.dismiss(appContext, item)
        }
    }

    /** Closes the "you stopped CallVault" card for this stop; a later stop shows it again. */
    fun dismissStoppedByUserCard() {
        stopCardLatest.start() // a reload that began before this dismissal must not bring the card back
        _uiState.value.stoppedByUserAtMillis?.let { preferences.setStopNoticeCardDismissedAt(it) }
        _uiState.update { it.copy(stoppedByUserAtMillis = null) }
    }

    /** Dismisses the "updated successfully" banner (clears its persisted state). */
    fun dismissUpdatedBanner() {
        preferences.setUpdateSuccessBannerVersion(null)
        _uiState.update { it.copy(updatedToVersion = null) }
    }

    /**
     * Marks [note] as seen so it never reappears on later updates. Persists the flag; the small
     * "updated successfully" banner is dismissed separately.
     *
     * Another note may still be due (a user who skipped a release can have more than one unseen), so
     * this re-selects rather than simply clearing.
     */
    fun markWhatsNewSeen() {
        preferences.setWhatsNewSeenVersion(com.baba.callvault.BuildConfig.VERSION_NAME)
        _uiState.update { it.copy(showWhatsNew = false) }
    }

    /** Whether the release note is due after an update. */
    private fun pendingWhatsNew(updatedToVersion: String?): Boolean = isWhatsNewDue(
        justUpdated = updatedToVersion != null,
        currentVersion = com.baba.callvault.BuildConfig.VERSION_NAME,
        seenForVersion = preferences.getWhatsNewSeenVersion(),
    )

    /**
     * Recomputes the [HomeStatus] (synchronous, cheap) and reloads the recordings list off the main
     * thread. Safe to call on first composition and on every ON_RESUME.
     */

    /**
     * Re-reads the list when something else changes the catalog.
     *
     * A Drive copy is stamped asynchronously — by the copy worker after a recording, a merge or an
     * un-merge, or by the scheduled sweep — and Home's list is a one-shot pass, so until now the
     * Drive badge only appeared after the app was restarted.
     *
     * Quiet on purpose: this reload does not raise the loading state, because a badge arriving in
     * the background should not flash a spinner over a list the user is reading. Debounced because a
     * sweep stamps many rows in quick succession and each one is a table write.
     */
    private fun watchCatalog() {
        viewModelScope.launch {
            RecordingDatabase.get(appContext).recordingDao().observeCopies()
                .map { rows -> rows.toSet() }
                .distinctUntilChanged()
                .drop(1) // the first emission is the state the current pass already rendered
                .debounce(CATALOG_SETTLE_MS)
                // A Drive sweep stamps a row per copied file, each a second or more apart, so the quiet gap
                // above never opens and the whole library (3000+ rows, 0.2-1.2 s each) was re-listed after
                // almost every file. At most one re-list per interval; the last change still lands.
                .sample(CATALOG_RELOAD_MIN_INTERVAL_MS)
                .collect { reloadListQuietly() }
        }
    }

    /**
     * Brings the audio file at [source] into the library as [kind]. See [AudioImport] for what that
     * involves, and [ImportedRecording] for what the kind decides.
     *
     * Runs in the ViewModel's scope, deliberately, not the screen's. Copying a long recording and
     * checking that it decodes takes a moment, and a rotation half way through a job scoped to the
     * composition would cancel it between the copy and the catalogue — leaving a file sitting in the
     * user's recordings folder that the app has no record of and no sweep will ever reconcile.
     *
     * The list is refreshed immediately on success rather than left to the catalog observer's
     * debounce: the user is standing in front of the screen that has to show what they just
     * imported, and a second of nothing reads as the import having failed.
     */
    fun importAudio(source: Uri, kind: ImportedRecording.Kind) {
        if (_uiState.value.isImporting) return
        _uiState.update { it.copy(isImporting = true, importRefusal = null) }
        viewModelScope.launch {
            val outcome = AudioImport.import(appContext, source, kind)
            when (outcome) {
                is AudioImport.Outcome.Imported -> {
                    refresh()
                    _uiState.update { it.copy(isImporting = false, importedName = outcome.displayName) }
                }
                is AudioImport.Outcome.Refused ->
                    _uiState.update { it.copy(isImporting = false, importRefusal = outcome.reason) }
            }
        }
    }

    /** The screen has opened the imported recording; stop offering it again. */
    fun importShown() {
        _uiState.update { it.copy(importedName = null) }
    }

    /** The user has read why the import was refused. */
    fun importRefusalSeen() {
        _uiState.update { it.copy(importRefusal = null) }
    }

    /**
     * Applies the master recording switch (Pause / Resume / Stop / Start). Runs the lifecycle work off the
     * main thread (a Stop/Start tears down or brings up the daemon), then refreshes the card.
     */
    fun setRecordingState(state: RecordingState) {
        viewModelScope.launch {
            if (state == RecordingState.ACTIVE) recordingTurnedOnAt = SystemClock.elapsedRealtime()
            withContext(Dispatchers.IO) { RecordingSwitch.apply(appContext, state) }
            refresh()
            // After turning on, keep the card honest while the recorder warms up: flip to "Starting up…"
            // only once the grace has passed without a connection (a ~1s warm-up never crosses it, so
            // nothing flashes), then back to "Ready" the moment it connects. Bounded so it cannot spin.
            if (state == RecordingState.ACTIVE) {
                val startedAt = recordingTurnedOnAt
                var shownStarting = false
                while (SystemClock.elapsedRealtime() - startedAt < STARTING_MAX_MS) {
                    if (RecorderConnection.isConnected) break
                    delay(STARTING_POLL_MS)
                    if (!shownStarting && SystemClock.elapsedRealtime() - startedAt >= STARTING_GRACE_MS) {
                        shownStarting = true
                        refresh() // crossed the grace without connecting → show STARTING
                    }
                }
                if (shownStarting) refresh() // connected (or timed out) → back to the real status
            }
        }
    }

    /**
     * The quick-settings Microphone access toggle (BabApps #409), asked through the recorder's shell off the main thread when
     * Home is shown; the card re-derives only when the answer changed. Cached for [MIC_TOGGLE_MAX_AGE_MS] so a resume
     * storm does not spawn a shell read each time.
     */
    private fun refreshMicToggle() {
        viewModelScope.launch {
            val changed = withContext(Dispatchers.IO) {
                val before = MicPrivacy.isBlocked()
                runCatching { MicPrivacy.refreshIfStale(appContext, "Home shown", MIC_TOGGLE_MAX_AGE_MS) }
                    .onFailure { AppLogger.w(TAG, SafeLine.of(UiLines.HOME_MIC_TOGGLE_READ_FAILED, Arg.failure(it)).render()) }
                before != MicPrivacy.isBlocked()
            }
            if (changed) { recomputeStatus() }
        }
    }

    /** Told by the screen when the app comes to the front or leaves it; see [QuietReloadGate]. */
    fun setUiVisible(visible: Boolean) = quietReloadGate.setUiVisible(visible)

    private fun reloadListQuietly() {
        if (!quietReloadGate.mayReloadQuietly()) {
            if (quietReloadGate.shouldLogSkip()) AppLogger.d(TAG, SafeLine.of(UiLines.HOME_QUIET_RELOAD_SKIPPED).render())
            return
        }
        if (listJob?.isActive == true) {
            listReloadPending = true
            return
        }
        startListPass(_uiState.value.status)
    }

    fun refresh() {
        if (!watchingCatalog) {
            watchingCatalog = true
            watchCatalog()
        }
        val updatedTo = preferences.getUpdateSuccessBannerVersion()
        // Shizuku mode needs Shizuku's binder, never asked on main: the last EXACT status stays (STARTING until there is one) and the list pass
        // below waits for an exact recompute; no READY is painted or swept on a guess (BabApps #505 r3).
        val status = if (preferences.getPrivilegedMode().needsShizuku) _uiState.value.status.takeIf { statusEvidence } ?: HomeStatus.STARTING else computeStatus()
        refreshMicToggle()
        val riskCard = com.baba.callvault.system.health.HomeRisk.refresh(appContext)
        _uiState.update {
            it.copy(
                status = status,
                isLoading = true,
                availableUpdateTag = preferences.getAvailableUpdateTag(),
                updatePopupTag = updatePopupTag(),
                privilegedMode = preferences.getPrivilegedMode(),
                updatedToVersion = updatedTo,
                // Shown only after an update, and only once for a given version.
                showWhatsNew = pendingWhatsNew(updatedTo),
                // Advisory when the USB default is a data mode (cheap cached read; never blocks/forces ADB).
                usbScreenLockRisk = UsbDefaultConfig.isScreenLockRisk(appContext),
                riskReasons = riskCard.reasons,
                riskUnchecked = riskCard.unchecked,
            )
        }
        // On main the status above came from the last worker reading (Shizuku's is never asked here); the exact one follows from a worker.
        if (preferences.getPrivilegedMode().needsShizuku) viewModelScope.launch { recomputeStatus() }
        evaluateKeepPairedAsk()
        reloadOptionalCards()
        reloadStoppedByUserCard()
        // An install-over can drop WRITE_SECURE_SETTINGS while the daemon stays warm (recording still
        // works). Whenever the grant is missing, silently try to restore it over any transport that's
        // already up (WD still on / loopback armed) — no user action, no adbd churn — so a later daemon
        // death stays recoverable. Recompute the status afterwards so any banner reflects the heal.
        if (SetupPrerequisites.shouldHealGrant(AdbShell.hasWriteSecureSettings(appContext), preferences.getPrivilegedMode())) {
            viewModelScope.launch {
                val healed = withContext(Dispatchers.IO) { AdbShell.tryHealWriteSecureSettings(appContext) }
                if (healed) { recomputeStatus() }
            }
        }
        // Coalesce rather than skip. refresh() is also how a delete gets the row off the screen, so
        // dropping a request outright would leave a deleted recording visible until the next resume.
        // One more pass is queued instead, and it runs once the in-flight one finishes.
        if (listJob?.isActive == true) {
            listReloadPending = true
            return
        }
        startListPass(status)
    }

    /**
     * Pull-to-refresh: everything [refresh] does, plus looking at the folders themselves.
     *
     * The list reads the catalog, so files added or deleted outside CallVault never showed (see
     * [DeviceFolderRescan]). The Drive presence pass that a list load enqueues every few hours is enqueued now, as its own worker
     * (G16 §3.1): nothing here waits for it, and the catalog watch puts its result on screen.
     */
    fun pullToRefresh() {
        if (_isPullRefreshing.value) return
        _isPullRefreshing.value = true
        viewModelScope.launch {
            try {
                // The Drive presence pass, now, in its own worker (unique, KEEP: a pass already queued is not doubled).
                withContext(Dispatchers.IO) {
                    DrivePresenceWorker.enqueueNow(appContext)
                    // A seed that gave up or waits for its hourly floor is started again: the user asked to look (G16-B r2, M1).
                    com.baba.callvault.data.recordings.CatalogSeed.onPull(appContext)
                }
                // The recording folder too, now even when its answer is bad (review C98): the list pass below may be
                // coalesced into one already running, which would skip this look.
                lookAtFolderIfStale(SafeLine.of(RescueLines.FOLDER_TRIGGER_PULL))
                withContext(Dispatchers.IO) { DeviceFolderRescan.run(appContext) }
                refresh()
                listJob?.join()
            } finally {
                _isPullRefreshing.value = false
            }
        }
    }

    /**
     * Home came into view (back to the front, or back from Settings or a section): look at the recording folder if
     * the stored answer is stale. OnePlus 9 Pro, 2026-11-20: an open Home brought back did not look again. Going back
     * to Home inside the app resumes nothing, so only a list pass ever looked, and on a resume the look waited behind
     * any list pass already running; this needs neither.
     */
    fun onHomeVisible() = lookAtFolderIfStale()

    private fun lookAtFolderIfStale(trigger: SafeLine = SafeLine.of(RescueLines.FOLDER_TRIGGER_HOME)) {
        HomeFolderLook.onVisible(appContext, trigger) {
            viewModelScope.launch { recomputeStatus() }
        }
    }

    private fun startListPass(status: HomeStatus) {
        listJob = viewModelScope.launch {
            // Look at the recording folder itself (review C98), without holding the list up (review 2026-11-20): the
            // status above came from the stored answer; a stale one is measured on the check's own thread and the
            // status is re-read when it is done.
            lookAtFolderIfStale()
            // In Shizuku mode the sweep's isReady comes only from an exact recompute (a guessed READY would not move the window forward).
            val current = if (preferences.getPrivilegedMode().needsShizuku) recomputeStatus() else status
            val (waiting, waitingBytes) = withContext(Dispatchers.IO) {
                // Call-watch recordings held until they can be judged (review H6) are counted too, so none waits unseen.
                (WaitingRecordings.count(appContext) + com.baba.callvault.services.recording.callwatch.CallWatchAdoption.heldCount(appContext)) to
                    WaitingRecordings.totalBytes(appContext)
            }
            _uiState.update { it.copy(waitingCalls = waiting, waitingBytes = waitingBytes) }
            val health = withContext(Dispatchers.IO) { sweepSetupHealth(current.isReady) }
            // The calls the sweep could not check (G12-A2): a soft line, never a failure card.
            val unchecked = withContext(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.data.health.UncheckedCalls.of(appContext).count(System.currentTimeMillis()) }.getOrDefault(0) }
            _uiState.update { it.copy(setupHealth = health, uncheckedCalls = unchecked) }
            // A recording deleted in Drive itself stays listed until something notices: the presence pass does, as its own worker
            // enqueued here every few hours, never run on this path (G16 §3.1).
            withContext(Dispatchers.IO) { DrivePresenceWorker.enqueueIfDue(appContext) }
            val listed = withContext(Dispatchers.IO) { RecordingsRepository.listRecordings(appContext) }
            // Split once, here, from the name alone. The name is the only place the kind lives, so a
            // catalog re-seed cannot lose it and no row anywhere has to carry a flag that could be
            // stale. See HomeUiState.transcribeOnly for why the split belongs here and not at each
            // of the dozen places that read the list.
            val (recordings, transcribeOnly) =
                listed.partition { !ImportedRecording.isTranscribeOnly(it.displayName) }
            val remembered = rememberedAppFilter.await()
            _uiState.update { state ->
                // A date or an app that no longer exists is cleared by the listing's own check, off the main thread
                // ([observeListingFilters]), so the user is never stuck on an empty, un-clearable filter. The contact query is
                // typed text and clears with its own x button, so it stays.
                state.copy(
                    recordings = recordings,
                    transcribeOnly = transcribeOnly,
                    isLoading = false,
                    hasLoaded = true,
                    appFilter = if (rememberedAppFilterApplied) state.appFilter else state.appFilter ?: remembered,
                )
            }
            rememberedAppFilterApplied = true
            if (_uiState.value.callsView) loadCalls()
            precomputeWaveforms(recordings)
            // What each recording is called, for the library pages to title a row before this list
            // is loaded next time. Off the UI path: the list is already on screen.
            LibraryLabels.refresh(appContext, recordings)
            // Exactly one catch-up pass, whatever number of refreshes arrived while this one ran.
            if (listReloadPending) {
                listReloadPending = false
                // Hidden meanwhile: the resume refresh does this pass for a user who can see it.
                if (quietReloadGate.mayReloadQuietly()) startListPass(statusOffMain())
            }
        }
    }

    /**
     * Draws the newest recordings ahead of time, so opening one has nothing to wait for.
     *
     * The shape has to be read off the audio, and until it has been, the playback screen shows a
     * resting line where the waveform goes — which looks like an empty control that later fills in
     * with a jolt. Doing the work here spends it while the user is still looking at the list.
     *
     * Only recordings made since the shape started being cached at call end have one; everything
     * recorded before that arrives here uncached, which is why this exists at all.
     *
     * Newest first, matching the list order, because that is the order they get opened in. The queue
     * ([WaveformDrawWorker]) draws them one at a time, behind whatever the user is actually doing.
     */
    private fun precomputeWaveforms(recordings: List<RecordingItem>) {
        // Queued, not run here. A draw owned by this screen died with it, and a long call takes
        // minutes to draw (issue #63). The queue runs one at a time, waits out calls and
        // transcriptions, and skips anything already drawn, so queueing again on every resume is
        // cheap. Long calls are no longer skipped: the queue is what makes drawing them affordable.
        // Only the ones with no cached shape (R40): every pass used to append all of them, so a phone
        // whose draws were waiting grew its queue by that many jobs on every Home visit.
        val newest = recordings.take(WAVEFORM_PRECOMPUTE_LIMIT)
        viewModelScope.launch(Dispatchers.IO) {
            newest
                .filterNot { RecordingExtrasRepository.hasWaveform(appContext, it.displayName) }
                .forEach { WaveformDrawWorker.enqueue(appContext, it.displayName, it.uri) }
        }
    }

    /**
     * Kicks off the update the banner advertises via a WorkManager job, so the download + install
     * survive the user leaving this screen (the outcome is reported through notifications). The
     * banner spinner is driven by [observeInstallWork] watching that job's state — never by this
     * call directly — so it can't get stuck if the ViewModel is torn down mid-install.
     */
    /** The version to prompt about once, or null when there is none or its popup was already shown. */
    private fun updatePopupTag(): String? =
        preferences.getAvailableUpdateTag()?.takeIf { it != preferences.getUpdatePopupShownTag() }

    /**
     * Records that the popup has been shown for [tag], so it appears once per version and never nags.
     * Called when the dialog is first shown; the banner and the notification are left untouched.
     */
    fun markUpdatePopupSeen(tag: String) {
        preferences.setUpdatePopupShownTag(tag)
        _uiState.update { it.copy(updatePopupTag = null) }
    }

    /**
     * The Update tap (W3-G17 3.2): starts the job on the right network, or opens the mobile-data question. Never starts while a
     * job is unfinished (its banner shows the wait and "Use mobile data" instead).
     */
    fun requestUpdateInstall() {
        if (_uiState.value.isUpdateInstalling) return
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { UpdateTap.request(appContext) }
            if (outcome is UpdateTap.Outcome.NeedsAnswer) _uiState.update { it.copy(updateAsk = outcome.ask) }
        }
    }

    /** The answer to the mobile-data question; [network] null closes it without starting anything. */
    fun answerUpdateAsk(network: UpdateDownloadNetwork?) {
        val ask = _uiState.value.updateAsk ?: return
        _uiState.update { it.copy(updateAsk = null) }
        viewModelScope.launch { withContext(Dispatchers.IO) { UpdateTap.answer(appContext, ask, network) } }
    }

    /** "Use mobile data" on the waiting banner. */
    fun useMobileDataForUpdate() {
        viewModelScope.launch { withContext(Dispatchers.IO) { UpdateTap.useMobileData(appContext) } }
    }

    /** Whether the whole APK of the advertised release is already cached, read off the main thread. */
    private suspend fun readUpdateDownloaded(): Boolean = withContext(Dispatchers.IO) {
        val tag = preferences.getAvailableUpdateTag() ?: return@withContext false
        UpdateManager.bytesStillToFetch(appContext, tag, preferences.getAvailableUpdateSize()) == 0L
    }

    /** Mirrors the install job's RUNNING/ENQUEUED state into [HomeUiState.isUpdateInstalling]. */
    private fun observeInstallWork() {
        viewModelScope.launch {
            WorkManager.getInstance(appContext)
                .getWorkInfosForUniqueWorkFlow(UpdateScheduler.INSTALL_WORK_NAME)
                .collect { infos ->
                    val running = infos.firstOrNull { info -> !info.state.isFinished }
                    val percent = running?.progress?.getInt(UpdateInstallWorker.KEY_PROGRESS, -1) ?: -1
                    val downloaded = readUpdateDownloaded()
                    _uiState.update {
                        it.copy(
                            isUpdateInstalling = UpdateInstallWorker.isBannerBusy(infos.map { it.state }),
                            updateProgressPercent = percent,
                            updateWait = UpdateBannerState.wait(infos),
                            updateDownloaded = downloaded,
                            availableUpdateTag = preferences.getAvailableUpdateTag(),
                            updatePopupTag = updatePopupTag()
                        )
                    }
                }
        }
    }

    /** Updates the active storage-source facet; the derived list re-computes on the next read. */
    fun setSourceFilter(filter: SourceFilter) {
        _uiState.update { it.copy(sourceFilter = filter) }
    }

    /** Updates the active call-direction facet; the derived list re-computes on the next read. */
    fun setDirectionFilter(filter: DirectionFilter) {
        _uiState.update { it.copy(directionFilter = filter) }
    }

    /** Selects a tag to filter to, or null for "all tags". */
    fun setTagFilter(tag: String?) {
        _uiState.update { it.copy(tagFilter = tag) }
    }

    /** Narrows the list to starred recordings, or back to all of them. */
    fun setFavouritesOnly(on: Boolean) {
        _uiState.update { it.copy(favouritesOnly = on) }
    }

    /** Sets how the list is ordered; the derived list re-sorts on the next read. */
    fun setSortOrder(order: RecordingSort) {
        _uiState.update { it.copy(sortOrder = order) }
    }

    /** Switches the Recordings page between its recordings and "All calls"; reads the call log when shown. */
    fun setCallsView(on: Boolean) {
        _uiState.update { it.copy(callsView = on) }
        if (on) loadCalls()
    }

    /** Sets the "All calls" filter chip. */
    fun setCallFilter(filter: CallHistory.Filter) {
        _uiState.update { it.copy(callFilter = filter) }
    }

    /** Reads the call log (and, when the opt-in is on, each call's SIM) for "All calls". */
    private fun loadCalls() {
        viewModelScope.launch {
            val (calls, sims) = withContext(Dispatchers.IO) {
                val calls = PhoneCallReader.since(appContext, 0L, CALL_HISTORY_LIMIT)
                val sims = if (!preferences.isShowSimLabelEnabled()) emptyMap() else {
                    val resolver = SimLabels.Resolver(appContext, appContext.getString(R.string.sim_label_word))
                    calls.mapNotNull { c -> resolver.simFor(c.accountComponent, c.accountId)?.let { c.startedAt to it.label } }.toMap()
                }
                calls to sims
            }
            _uiState.update { it.copy(phoneCalls = calls, callSimLabels = sims, callsLoaded = true) }
        }
    }

    /** Sets what the search line holds; empty for "all contacts". */
    fun setContactQuery(query: String) {
        _uiState.update { it.copy(contactQuery = query, contentHits = if (query.isBlank()) emptyMap() else it.contentHits) }
        contentSearchJob?.cancel()
        if (query.isBlank()) return
        // The summary and transcript indexes, one pause after the last keystroke rather than one
        // query per key. Name and tag matches show at once; these join when the indexes answer.
        contentSearchJob = viewModelScope.launch {
            delay(CONTENT_SEARCH_DEBOUNCE_MS)
            val hits = withContext(Dispatchers.IO) { TranscriptRepository.searchContent(appContext, query) }
            _uiState.update { if (it.contactQuery == query) it.copy(contentHits = hits) else it }
        }
    }

    /** Turns every chip filter off (source, direction, date, tag, starred, app); the search line is left alone. */
    fun clearFilters() {
        _uiState.update {
            it.copy(
                sourceFilter = SourceFilter.ALL,
                directionFilter = DirectionFilter.ALL,
                dateFilter = null,
                tagFilter = null,
                favouritesOnly = false,
                appFilter = null,
            )
        }
        rememberAppFilter(null)
    }

    /** Narrows the list to one origin ([com.baba.callvault.data.recordings.CallOrigin.key]) or, with null, to every origin; remembered on this phone. */
    fun setAppFilter(key: String?) {
        _uiState.update { it.copy(appFilter = key) }
        rememberAppFilter(key)
    }

    /** `apply()` on an IO thread: the user's own choice, never written by a build. */
    private fun rememberAppFilter(key: String?) {
        viewModelScope.launch(Dispatchers.IO) { com.baba.callvault.utils.runCatchingSuspend { preferences.setHomeAppFilter(key) } }
    }

    /** Selects a specific day key to filter to, or null for "all dates". */
    fun setDateFilter(dayKey: String?) {
        _uiState.update { it.copy(dateFilter = dayKey) }
    }

    /**
     * Derives the current [HomeStatus] by delegating to [SetupPrerequisites.missing] — the single
     * definition of "is this setup capable of recording right now", shared with
     * [com.baba.callvault.services.call.CallSessionManager] so the two can never drift. First match
     * wins:
     *  1. NO_FOLDER        — no device recording folder configured.
     *  2. NOT_PAIRED       — Wireless Debugging pairing was never completed in setup.
     *  3. DEV_OPTIONS_OFF  — the Developer options master toggle is disabled, so Wireless debugging
     *                        (and with it the recorder daemon) cannot function; recordings come out
     *                        empty while everything else still "looks" configured.
     *  4. UPDATE_REGRANT_NEEDED — WRITE_SECURE_SETTINGS gone (an install-over dropped the grant) AND
     *                        the daemon is disconnected, i.e. the next call genuinely couldn't be
     *                        recorded (can't relaunch without the grant). While the daemon binder is
     *                        connected, recording already works right now regardless of the grant, so
     *                        this does NOT alarm — showing "recording paused" then was a false warning
     *                        a user hit. refresh() still tries a silent, non-churning self-heal whenever
     *                        the grant is missing.
     *  5. RECOVERY_STUCK   — everything is configured, but relaunching the recorder daemon has failed
     *                        repeatedly, so the next call would not be recorded. Gated on the failure
     *                        streak, NOT on the daemon being down: an idle daemon is normal (see below)
     *                        and must never alarm. Added after 2026-08-18, where a device sat with a
     *                        dead recorder across an app restart and a reboot and the app said nothing
     *                        at all — the outage was invisible until someone thought to check.
     *  6. READY            — everything looks good.
     *
     * By design, Wireless Debugging (ADB) is INTENTIONALLY transient: it is turned off between
     * calls and recording flows over the privileged daemon's binder, not over ADB. So a live
     * [AdbConnectionManager] disconnect is the NORMAL, HEALTHY state and is deliberately NOT
     * checked here. Likewise the daemon launches on demand, so an idle binder is fine and never
     * turns the card red.
     *
     * All checks are synchronous, cheap reads (AppPreferences + one Settings.Global int); none
     * launch the daemon or do I/O.
     */
    /** [computeStatus] on a worker: its checks read Shizuku's binder (BabApps #505), which must never be waited on from the main thread. */
    private suspend fun statusOffMain(): HomeStatus = withContext(Dispatchers.IO) { computeStatus() }

    /** Recomputes the status off main and publishes it, unless a newer recompute began meanwhile (BabApps #505: concurrent IO results must not land out of order). */
    private suspend fun recomputeStatus(): HomeStatus {
        val ticket = statusTicket.incrementAndGet()
        val status = statusOffMain()
        statusEvidence = true
        if (ticket == statusTicket.get()) _uiState.update { it.copy(status = status) }
        return status
    }

    private fun computeStatus(): HomeStatus {
        // The master switch is the user's explicit intent and outranks everything else: when they have
        // turned recording off, say so plainly (and don't record) rather than showing a setup state they
        // didn't ask about. A setup problem, if any, surfaces when they turn it back on.
        when (AppPreferences(appContext).getRecordingState()) {
            RecordingState.STOPPED -> return HomeStatus.STOPPED
            RecordingState.ACTIVE -> Unit
        }
        // A call is being recorded: that is the truth to show, whatever the setup checks below would say.
        statusForLive(SharedStatusNotice.live, RecorderConnection.isConnected)?.let { return it }
        // Just turned on and still warming up past the grace: say "Starting up…" honestly rather than
        // claiming Ready. A fast warm-up (~1s) never crosses STARTING_GRACE_MS, so this never flashes for
        // the common case; capped at STARTING_MAX_MS so a long-settled daemon that later drops is left to
        // the normal status, not frozen here.
        val startedAt = recordingTurnedOnAt
        if (startedAt > 0L && !RecorderConnection.isConnected) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (elapsed in STARTING_GRACE_MS until STARTING_MAX_MS) return HomeStatus.STARTING
        }
        val base = baseStatus()
        // A lost pairing outranks what follows from it: with Android refusing our key the grant cannot be
        // healed and the recorder cannot be relaunched, and "Pair again" is the only thing that fixes either.
        // Built-in mode only — Shizuku users never pair with CallVault. See [PairingLoss].
        val pairingDependent = base == HomeStatus.READY || base == HomeStatus.RECOVERY_STUCK ||
            base == HomeStatus.UPDATE_REGRANT_NEEDED
        // A recorder that is connected outranks a lost-pairing count: the pairing it came through works (G04-C, #399).
        return withPairingLoss(
            base = base,
            pairingDependent = pairingDependent,
            recorderConnected = RecorderConnection.isConnected,
            shizukuMode = AppPreferences(appContext).getPrivilegedMode().needsShizuku,
            pairingLost = { PairingLoss.isLost(appContext) },
        )
    }

    private fun baseStatus(): HomeStatus = when (SetupPrerequisites.missing(appContext)) {
        Prerequisite.RECORDING_FOLDER -> HomeStatus.NO_FOLDER
        Prerequisite.FOLDER_UNAVAILABLE -> HomeStatus.FOLDER_UNAVAILABLE
        Prerequisite.ADB_PAIRING -> HomeStatus.NOT_PAIRED
        Prerequisite.DEVELOPER_OPTIONS -> HomeStatus.DEV_OPTIONS_OFF
        Prerequisite.SECURE_SETTINGS_GRANT -> HomeStatus.UPDATE_REGRANT_NEEDED
        // Shizuku has to be started again after every reboot, so this is the one a Shizuku user
        // will actually see — and it is fixable by them, in one tap, once they know.
        Prerequisite.SHIZUKU -> HomeStatus.SHIZUKU_NOT_READY
        Prerequisite.SHIZUKU_NOT_ANSWERING -> HomeStatus.SHIZUKU_NOT_ANSWERING
        // Everything is configured, so the only remaining question is whether the recorder can actually
        // be brought up. Gated on the recovery streak rather than on the daemon simply being down —
        // an idle daemon is the normal, healthy state and must never turn the card red.
        null -> pickConfiguredStatus(
            recorderDown = ::recorderDownStatus,
            battery = ::batteryExemptionStatus,
            recoveryStuck = { DaemonKeepAliveService.isRecoveryStuck(shizukuMode = AppPreferences(appContext).getPrivilegedMode().needsShizuku) },
            handoverTold = { if (com.baba.callvault.server.SideloadHandoverWiring.needsWifiNotice()) HomeStatus.HANDOVER_NEEDS_WIFI else null },
            micOff = { if (MicPrivacy.isBlocked()) HomeStatus.MIC_OFF else null },
            // Same reader as 4720 (G08-A1): a proven lost Phone permission while recording is ACTIVE; unknown shows nothing.
            phoneOff = { if (SetupItemsOff.required(appContext) == true) HomeStatus.PHONE_PERMISSION_OFF else null },
        )
    }

    /**
     * N26 / Q53: Error only after Android really refused a call start and the exemption is still off (behaviour
     * measured); a Warning when nothing keeping the app allowed to start the recorder is running right now.
     */
    private fun batteryExemptionStatus(): HomeStatus? = runCatching {
        val exempt = PermissionChecks.hasBatteryExemption(appContext)
        if (ForegroundStartGuard.shouldWarnAboutBattery(ForegroundStartGuard.refusedAt(appContext), exempt)) {
            return@runCatching HomeStatus.BATTERY_EXEMPTION_NEEDED
        }
        val advised = ForegroundStartGuard.setupNeedsBatteryExemption(
            keepAliveRunning = DaemonKeepAliveService.isRunning || CallMonitorService.isListening,
            recordingAllowed = AppPreferences(appContext).getRecordingState().isRecordingAllowed,
            batteryExempt = exempt,
            sdkInt = Build.VERSION.SDK_INT,
        )
        val processAge = SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        if (!advised || !ForegroundStartGuard.hasSettled(processAge, ForegroundStartGuard.keepAliveStartRefused)) {
            return@runCatching null
        }
        if (!batteryAskLogged) {
            batteryAskLogged = true
            val advice: SafeLine = ForegroundStartGuard.describeSetup(Build.VERSION.SDK_INT)
            UsbDebuggingEvents.record(appContext, advice)
        }
        HomeStatus.BATTERY_EXEMPTION_ADVISED
    }.getOrNull()

    /**
     * The named cause the recorder is down for, using the notification's own rule ([ReadinessNoticeText.current]),
     * so the card never says "Ready" under a notification that says "Calls aren't being recorded" (review C97).
     * Both modes: Shizuku mode's causes come from the same rule (G07-B §3.2). A live recorder is flagged only when the same rule says
     * NEEDS_WIFI over it: connected, but Wi-Fi gone with USB debugging off, so it cannot outlive adbd (#115, G04-D).
     */
    private fun recorderDownStatus(): HomeStatus? = runCatching {
        if (RecorderConnection.isConnected) {
            return@runCatching if (ReadinessNoticeText.current(appContext, ready = true) == ReadinessNotice.NEEDS_WIFI) needsWifiStatus(com.baba.callvault.services.recording.ReadinessWifiWords.restartWordsNow(appContext, preferences.isOfflineRecordingEnabled())) else null
        }
        val notice = ReadinessNoticeText.current(appContext, ready = false)
        // A possible Auto Blocker (message only) names the generic "stuck" card; every named cause keeps its own (BabApps #418).
        val maybeAutoBlocker = notice == ReadinessNotice.STUCK &&
            com.baba.callvault.integrations.adb.AutoBlocker.cachedVerdict() == com.baba.callvault.integrations.adb.AutoBlockerVerdict.INFERRED
        if (maybeAutoBlocker) return@runCatching HomeStatus.AUTO_BLOCKER_MAYBE
        statusForNotice(
            notice,
            usbDebuggingOn = notice == ReadinessNotice.WD_OFF_BY_USER && AdbShell.usbDebuggingState(appContext).isOn,
            autoBlockerInferred = com.baba.callvault.integrations.adb.AutoBlocker.cachedVerdict() != com.baba.callvault.integrations.adb.AutoBlockerVerdict.CONFIRMED,
            askingWho = com.baba.callvault.integrations.adb.WdLedger.of(appContext).wish == com.baba.callvault.integrations.adb.UserWdWish.ASKING,
            recorderDownAlerted = com.baba.callvault.services.recording.RecorderDownState.alerted,
            restartWords = com.baba.callvault.services.recording.ReadinessWifiWords.restartWordsNow(appContext, preferences.isOfflineRecordingEnabled()),
        )
    }.getOrNull()

    /** Reconciles the call log and derives the card's second line; the work and its notes live in [sweepHomeSetupHealth] (moved out of this file, C182). IO-bound: off the main thread. */
    private fun sweepSetupHealth(isReady: Boolean): SetupHealth = sweepHomeSetupHealth(appContext, preferences, isReady)

    /**
     * Deletes [item] from disk (and any same-named copy in the other configured folder) off the main
     * thread, then reloads the recordings list. If [item] is the track currently loaded in the inline
     * player, playback is stopped first.
     */
    // ---- Merging ------------------------------------------------------------------------------

    /**
     * The other calls with this one's number that could continue it, newest first.
     *
     * The rule itself lives in [MergeCandidates], where it can be proved at a desk: a merge deletes
     * the parts it consumed, so a row offered here by mistake is audio the user does not get back.
     */
    fun mergeCandidates(primary: RecordingItem): List<RecordingItem> =
        MergeCandidates.of(
            primary,
            _uiState.value.recordings,
            // The voicemail label in the phone's language, which the file-name formatter writes for voicemail.
            setOf(appContext.getString(R.string.voicemail_contact_label)),
        )

    /**
     * How many calls each merged recording holds, as one query.
     *
     * One query for the whole list, never one per row. Asking per row is precisely the shape that
     * made the list slower the more recordings someone kept — see the duration cache — and it would
     * be no better here for being a cheaper query.
     */
    suspend fun mergedCounts(): Map<String, Int> =
        withContext(Dispatchers.IO) {
            RecordingDatabase.get(appContext).mergePartDao().partCounts()
                .associate { it.mergedName to it.partCount }
        }

    /** The parts of a merged recording, labelled for the un-merge confirmation. */
    suspend fun mergedPartLabels(displayName: String): List<String> =
        withContext(Dispatchers.IO) {
            RecordingDatabase.get(appContext).mergePartDao().partsOf(displayName).map { it.partName }
        }

    /**
     * Joins [primary] and [others] into one recording, in that order.
     *
     * [onDone] gets null on success or a message to show. The work is all in [MergeService], which
     * verifies the joined file before deleting anything.
     */
    fun merge(
        primary: String,
        others: List<String>,
        onPartProgress: (Int) -> Unit = {},
        onPhase: (MergePhase) -> Unit = {},
        onDone: (MergeFailure?) -> Unit,
    ) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                MergeService.merge(
                    appContext, primary, others,
                    onPartProgress = { index ->
                        // Back to the main thread: this drives a dialog the user is watching.
                        viewModelScope.launch { onPartProgress(index) }
                    },
                    onPhase = { phase ->
                        viewModelScope.launch { onPhase(phase) }
                    },
                )
            }
            refresh()
            onDone(
                when (outcome) {
                    is MergeService.Outcome.Merged -> null
                    is MergeService.Outcome.Refused -> outcome.failure
                    is MergeService.Outcome.Failed -> outcome.failure
                    is MergeService.Outcome.UnMerged -> null
                }
            )
        }
    }

    /** Cuts a merged recording back into the calls it was made from. */
    fun unMerge(
        mergedName: String,
        onPartProgress: (Int, Boolean) -> Unit = { _, _ -> },
        onDone: (MergeFailure?) -> Unit,
    ) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                MergeService.unMerge(appContext, mergedName) { index, finished ->
                    // Straight back to the main thread: this drives a list the user is watching.
                    viewModelScope.launch { onPartProgress(index, finished) }
                }
            }
            refresh()
            onDone(
                when (outcome) {
                    is MergeService.Outcome.UnMerged -> null
                    is MergeService.Outcome.Refused -> outcome.failure
                    is MergeService.Outcome.Failed -> outcome.failure
                    is MergeService.Outcome.Merged -> null
                }
            )
        }
    }

    fun dismissDeleteOutcome() {
        _deleteOutcome.value = null
    }

    /** Tries the copies that survived again, each with the choice its first tap made (#539 U6: a trash retry moves, a delete deletes). */
    fun retryDelete() {
        val left = _deleteOutcome.value?.survivors?.map { it.uri } ?: return
        _deleteOutcome.value = null
        _uiState.update { it.copy(deletingUris = it.deletingUris + left) }
        viewModelScope.launch { retryCopies(left) }
    }

    private suspend fun retryCopies(uris: List<Uri>) {
        val (trash, permanent) = trashDeletes.takeRetry(uris, withContext(Dispatchers.IO) { TrashDeleteRouter.unknownRetryChoice(appContext) })
        if (permanent.isNotEmpty()) finishDelete(RecordingDeleter.deleteCopies(appContext, permanent), permanent.toSet())
        if (trash.isNotEmpty()) finishDelete(trashDeletes.outcomeOf(TrashDeleteRouter.retry(appContext, trash, DeleteChoice.TRASH), isRetry = true), trash.toSet())
    }

    /**
     * "Choose folder" in the delete dialog (BabApps #557): a device copy was kept because its own folder could not be read. The
     * picked folder's access is taken (the recordings folder setting is NOT changed: this is a re-grant, not a folder switch), then
     * the pending-delete drain and the rescan finish what the user asked for. A copy that is still there afterwards is tried once
     * more through the normal delete, so the dialog comes back with the truth (the wrong folder was picked, or it is still
     * unreadable) instead of a silent no-op.
     */
    fun regrantDeleteFolder(picked: Uri) {
        val kept = _deleteOutcome.value?.survivors.orEmpty()
        _deleteOutcome.value = null
        viewModelScope.launch {
            val left = withContext(Dispatchers.IO) {
                val granted = runCatchingSuspend { appContext.takePersistableFolderPermission(picked) }
                    .onFailure { AppLogger.w("CV:HomeViewModel", "The re-picked folder's access could not be kept: ${it.javaClass.simpleName}") }
                    .isSuccess
                if (granted) {
                    runCatchingSuspend { com.baba.callvault.data.userdata.FolderHealth.refresh(appContext) }
                    RecordingDeleter.drain(appContext)
                    DeviceFolderRescan.run(appContext)
                }
                val dao = RecordingDatabase.get(appContext).recordingDao()
                kept.map { it.uri }.filter { u -> runCatchingSuspend { dao.findByUri(u.toString()) }.getOrNull() != null }
            }
            if (left.isEmpty()) refresh() else {
                _uiState.update { it.copy(deletingUris = it.deletingUris + left) }
                retryCopies(left)
            }
        }
    }

    /** Shows what survived (if anything), reloads the list and clears the rows' spinners. */
    private suspend fun finishDelete(outcome: RecordingDeleter.DeleteOutcome, uris: Set<Uri>) {
        // Merged with a dialog still open: a second delete must not hide the first one's surviving copies.
        _deleteOutcome.update { earlier -> (if (outcome.isComplete) earlier else outcome.mergedWith(earlier)) }
        refresh()
        _uiState.update { it.copy(deletingUris = it.deletingUris - uris) }
    }

    /** The last trash this screen made, for the "Moved to trash · Undo" snackbar (part C shows it). Null: nothing to show. */
    data class TrashSnack(val names: List<String>, val markedInPlace: Int)

    /** U1/U2 with the dialog's answer (or the setting's, when the dialog did not ask). */
    fun deleteRecording(item: RecordingItem, choice: DeleteChoice) = deleteRecordings(listOf(item), choice)

    /** U3 with the dialog's answer. One snackbar for the batch. */
    fun deleteRecordings(items: List<RecordingItem>, choice: DeleteChoice) =
        startWholeDelete(items) { finishRouted(TrashDeleteRouter.deleteWhole(appContext, items, choice), it) }

    /** The snackbar's Undo: restores [names] (RECORDING entries) now. What could not be restored stays in the trash (logged). */
    fun undoTrash(names: List<String>) {
        if (names.isEmpty()) return
        trashDeletes.clearSnack()
        val (keys, unmatched) = trashDeletes.undoKeysFor(names)
        viewModelScope.launch { withContext(Dispatchers.IO) { TrashUndo.restore(appContext, keys, unmatched) }; refresh() }
    }

    private suspend fun finishRouted(routed: TrashDeleteRouter.Routed, uris: Set<Uri>) = finishDelete(trashDeletes.outcomeOf(routed), uris)

    fun dismissTrashSnack() = trashDeletes.clearSnack()

    fun deleteRecording(item: RecordingItem) = deleteRecordings(listOf(item))

    /**
     * Deletes ONLY the single file at [uri] (one physical copy, e.g. just the Device or just the Drive copy of a BOTH
     * recording), then reloads the list. If that exact [uri] is the track loaded in the inline player, playback is stopped first.
     */
    fun deleteUri(uri: Uri) = deleteUris(listOf(uri))

    /**
     * Deletes every file in [uris] (a bulk delete from a multi-selection) and reloads the list once at the end. The whole
     * set is marked as deleting up front so every row shows its spinner together.
     */
    fun deleteUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (playback.value.activeUri in uris) PlaybackSession.stop(PlaybackSession.StopReason.USER)
        _uiState.update { it.copy(deletingUris = it.deletingUris + uris) }
        viewModelScope.launch { finishDelete(RecordingDeleter.deleteCopies(appContext, uris), uris.toSet()) }
    }

    /**
     * "This phone only" / "Drive only" on a two-copy recording (G11-A, N2-026): the pinned copy is found first, and only
     * that file is deleted; when it cannot be found exactly once, nothing is deleted and the user is told.
     */
    fun deletePinnedCopy(item: RecordingItem, action: com.baba.callvault.ui.common.DeleteAction.PinnedCopy) {
        viewModelScope.launch {
            when (val r = com.baba.callvault.data.recordings.PinnedCopyResolver.resolve(appContext, item.displayName, action.kind, action.pin)) {
                is com.baba.callvault.data.recordings.PinnedCopyResolver.Resolution.Resolved -> deleteUris(listOf(r.uri))
                com.baba.callvault.data.recordings.PinnedCopyResolver.Resolution.Unknown ->
                    com.baba.callvault.data.UserWrites.tell(appContext, com.baba.callvault.R.string.delete_copy_not_found)
            }
        }
    }

    /**
     * Deletes a whole multi-selection thoroughly (every copy of each recording, matched by name, plus sidecars), batched:
     * the "delete both copies" bulk path. The per-URI [deleteUris] stays for a narrowed Device-only / Drive-only bulk delete.
     */
    fun deleteRecordings(items: List<RecordingItem>) =
        startWholeDelete(items) { finishDelete(RecordingDeleter.deleteRecordings(appContext, items), it) }

    /** Stops the player on any copy of [items], marks them deleting, runs [act]: not cancellable, journalled first (#258, #539 F1). */
    private fun startWholeDelete(items: List<RecordingItem>, act: suspend (Set<Uri>) -> Unit) {
        if (items.isEmpty()) return
        val uris = items.map { it.uri }
        val active = playback.value.activeUri
        if (active != null && items.any { active == it.uri || active == it.localUri || active == it.driveUri }) {
            PlaybackSession.stop(PlaybackSession.StopReason.USER)
        }
        _uiState.update { it.copy(deletingUris = it.deletingUris + uris) }
        viewModelScope.launch { act(uris.toSet()) }
    }

    /** Starts inline playback of [item]'s primary copy. */
    fun play(item: RecordingItem) = PlaybackSession.play(appContext, item.displayName, item.uri)

    /** The catalogued name of the recording whose copy is at [uri], or null (the notice then shows no name). */
    private fun nameOf(uri: Uri): String? =
        _uiState.value.recordings.firstOrNull { it.uri == uri || it.localUri == uri || it.driveUri == uri }?.displayName

    /**
     * Starts inline playback of a specific [uri]. Used by a BOTH item's expanded section so the
     * device and Drive copies are individually playable; playback state is keyed by this Uri so the
     * correct sub-entry highlights as active.
     */
    fun play(uri: Uri) = PlaybackSession.play(appContext, nameOf(uri), uri)

    /** Pauses the inline player. */
    fun pausePlayback() = playbackController.pause()

    /** Resumes the inline player. */
    fun resumePlayback() = PlaybackSession.resume(appContext)

    /** Seeks the inline player to [positionMs]. */
    fun seekTo(positionMs: Int) = playbackController.seekTo(positionMs)

    /**
     * Plays [uri] from [positionMs], whether or not it is the track already loaded.
     *
     * This is what a timestamp is *for* — tapping a transcript line, or a search result, means "play
     * from there". A plain [seekTo] cannot do it: on any recording that is not already prepared it is
     * clamped to a duration of zero and silently starts from the beginning instead.
     */
    fun playFrom(uri: Uri, positionMs: Int) {
        when (PlaybackJump.planFor(playback.value.activeUri, playback.value.phase, uri)) {
            PlaybackJump.SEEK_NOW -> {
                playbackController.seekTo(positionMs)
                // Then play. Tapping a line asks to *hear* it, not to move a cursor — and a seek
                // that left a paused player paused read as the tap having done nothing at all.
                // Harmless while already playing: start() on a started MediaPlayer is a no-op.
                PlaybackSession.resume(appContext)
            }
            PlaybackJump.LOAD_THEN_SEEK -> PlaybackSession.play(appContext, nameOf(uri), uri, positionMs)
        }
    }

    /**
     * A tap on the waveform: moves the loaded track, or starts [uri] at [positionMs] when it is not loaded (N2-136). See
     * [PlaybackControls.seekOrStart].
     */
    fun seekOrStart(uri: Uri, positionMs: Int) {
        when (PlaybackControls.seekOrStart(playback.value, uri)) {
            PlaybackControls.SeekPlan.SEEK_LOADED -> playbackController.seekTo(positionMs)
            PlaybackControls.SeekPlan.START_THERE -> PlaybackSession.play(appContext, nameOf(uri), uri, positionMs)
        }
    }

    /**
     * Tells which recordings' pages are showing. A name that was showing and no longer is has been left: its page draw is cancelled
     * (G11-C §4.1), so opening another recording never waits for a decode nobody is looking at.
     */
    fun pageDrawsShowing(names: Set<String>) {
        val left = pageDrawNames - names
        pageDrawNames = names
        left.forEach { WaveformDrawWorker.cancelPage(appContext, it) }
    }

    /** Stops playback and unloads the track. Used when leaving the screen that started it. */
    fun stopPlayback() = PlaybackSession.stop(PlaybackSession.StopReason.USER)

    /** Moves playback by [deltaMs], clamped inside the recording. */
    fun skipPlayback(deltaMs: Int) = playbackController.skip(deltaMs)

    /** Steps the playback rate to the next value in the cycle. */
    fun cyclePlaybackSpeed() = playbackController.cycleSpeed()

    /** Pushes the latest player position into state; called by a UI ticker while playing. */
    fun syncPlaybackPosition() = playbackController.syncPosition()

    /** True if [uri] is the track currently loaded in the inline player. */
    fun isActive(uri: Uri): Boolean = playback.value.activeUri == uri

    override fun onCleared() {
        preferences.unregisterChangeListener(prefsListener)
        healthListener?.let { SetupHealthStore(appContext).unregisterCardListener(it) }
        // The player is the process's ([PlaybackSession]); the ViewModel ending is not a reason to stop it (GitHub #96).
        super.onCleared()
    }

    companion object {
        /**
         * The one mapping from the notification's notice to what the Home card says while the recorder is down
         * (review C97): every named cause the keep-alive treats as unrecoverable. Null when the notice is not
         * one of those (ready, starting, or a cause the card already shows another way).
         */
        /**
         * First problem wins; each source is read exactly once. Reading one twice (once to test, once to use)
         * let a recorder that connected in between turn the second read into null and crash Home.
         */
        internal fun pickConfiguredStatus(
            recorderDown: () -> HomeStatus?,
            battery: () -> HomeStatus?,
            recoveryStuck: () -> Boolean,
            micOff: () -> HomeStatus? = { null },
            phoneOff: () -> HomeStatus? = { null },
            handoverTold: () -> HomeStatus? = { null },
        ): HomeStatus =
            // The hand-over's own notice names the update as the cause only when Wi-Fi IS the blocker (r2 M4): never on a Wi-Fi phone right after the
            // update, and never above a named cause (Wireless debugging off by the user, pairing lost, ...), whose own card says what to do.
            (recorderDown().let { down -> if ((down == HomeStatus.NEEDS_WIFI || down == HomeStatus.NEEDS_WIFI_RESTARTED || down == HomeStatus.NEEDS_WIFI_UNTIL) && handoverTold() != null) HomeStatus.HANDOVER_NEEDS_WIFI else down }) ?: micOff() ?: phoneOff() ?: battery() ?: if (recoveryStuck()) HomeStatus.RECOVERY_STUCK else HomeStatus.READY

        /**
         * The card for a live recording (UI-1), or null when none is running and the normal checks decide. Only while the
         * recorder is connected: a recorder that died mid-call must show as down, not as recording.
         */
        internal fun statusForLive(live: SharedStatusNotice.Live, recorderConnected: Boolean): HomeStatus? = when {
            !recorderConnected -> null
            else -> statusForLiveState(live)
        }

        private fun statusForLiveState(live: SharedStatusNotice.Live): HomeStatus? = when (live) {
            SharedStatusNotice.Live.NONE -> null
            SharedStatusNotice.Live.RECORDING -> HomeStatus.RECORDING
            SharedStatusNotice.Live.PAUSED -> HomeStatus.RECORDING_PAUSED
        }

        internal fun statusForNotice(
            notice: ReadinessNotice,
            usbDebuggingOn: Boolean = false,
            autoBlockerInferred: Boolean = false,
            askingWho: Boolean = false,
            recorderDownAlerted: Boolean = false, restartWords: com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords = com.baba.callvault.services.recording.ReadinessWifiWords.RestartWords.TODAY,
        ): HomeStatus? = when (notice) {
            // #554 R2-M1: all three off-Wi-Fi notices; with offline recording on, never the card that says to turn it on.
            ReadinessNotice.NEEDS_WIFI_TO_RESTART, ReadinessNotice.NEEDS_WIFI, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED -> needsWifiStatus(restartWords)
            ReadinessNotice.AUTO_BLOCKER -> if (autoBlockerInferred) HomeStatus.AUTO_BLOCKER_MAYBE else HomeStatus.AUTO_BLOCKER
            ReadinessNotice.WD_OFF_BY_USER ->
                if (askingWho) HomeStatus.WD_OFF_ASKING else if (usbDebuggingOn) HomeStatus.WD_OFF_BY_USER_USB_ON else HomeStatus.WD_OFF_BY_USER
            // G07-B §3.3: the card says what the notification says.
            ReadinessNotice.WIFI_UP_ALLOW_PROMPT -> HomeStatus.WIFI_ALLOW_PROMPT
            ReadinessNotice.NO_DEBUGGING -> HomeStatus.NO_DEBUGGING
            // G04-E: every armed state where the next call would NOT be recorded names itself, in the notification's words; never Ready.
            ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI -> HomeStatus.ARMED_NO_WIFI
            ReadinessNotice.ARMED_CHECKING -> HomeStatus.ARMED_CHECKING
            ReadinessNotice.ARMED_NEEDS_ALLOW -> HomeStatus.ARMED_NEEDS_ALLOW
            ReadinessNotice.ARMED_NETWORK_UNREADABLE -> HomeStatus.ARMED_NETWORK_UNREADABLE
            // The same card SetupPrerequisites already shows for these, so the two can never disagree.
            ReadinessNotice.SHIZUKU_NOT_RUNNING, ReadinessNotice.SHIZUKU_NO_PERMISSION -> HomeStatus.SHIZUKU_NOT_READY
            ReadinessNotice.SHIZUKU_NO_BIND -> HomeStatus.SHIZUKU_NO_BIND
            ReadinessNotice.SHIZUKU_KILLED -> HomeStatus.SHIZUKU_KILLED
            // The streak decides (recoveryStuck() -> RECOVERY_STUCK).
            ReadinessNotice.STUCK -> null
            // Before the R1 alert an idle relaunch must not flash red; after it, never Ready under "Calls are not being recorded".
            ReadinessNotice.STARTING -> if (recorderDownAlerted) HomeStatus.RECORDER_DOWN else null
            // computeStatus shows PAIRING_LOST itself; the ready notices only occur while connected.
            ReadinessNotice.PAIRING_LOST, ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED, ReadinessNotice.MIC_OFF,
            // G04-E (#124): the recorder is down on purpose between calls. Armed on a trusted network, the next call IS recorded: ready, no card.
            ReadinessNotice.ARMED_FOR_CALLS,
            ReadinessNotice.PHONE_PERMISSION_OFF -> null
        }

        /**
         * PAIRING_LOST over [base] only for a pairing-dependent status, in built-in mode, with no recorder connected (G04-C, #399, N2-102):
         * a connected recorder proves the pairing works. [pairingLost] is read last, so it is never read when an earlier input rules it out.
         */
        internal fun withPairingLoss(
            base: HomeStatus,
            pairingDependent: Boolean,
            recorderConnected: Boolean,
            shizukuMode: Boolean,
            pairingLost: () -> Boolean,
        ): HomeStatus =
            if (pairingDependent && !recorderConnected && !shizukuMode && pairingLost()) HomeStatus.PAIRING_LOST else base

        /** How many call-log entries "All calls" reads: plenty for scrolling back weeks, bounded for a big log. */
        private const val CALL_HISTORY_LIMIT = 500
        /** How long the catalog must stop changing before the list is re-read. */
        private const val CATALOG_SETTLE_MS = 400L
        private const val CATALOG_RELOAD_MIN_INTERVAL_MS = 5_000L

        /** After turning recording on, how long the recorder may warm up before the card admits "Starting up…". */
        private const val STARTING_GRACE_MS = 3_000L
        /** Upper bound on the "Starting up…" window, so a long-settled recorder that later drops is not frozen in it. */
        private const val STARTING_MAX_MS = 60_000L
        /** How often to re-check the recorder's connection while it warms up. */
        private const val STARTING_POLL_MS = 500L

        private const val TAG = "CV:HomeViewModel"

        /** A microphone-toggle reading younger than this is reused when Home is shown. */
        private const val MIC_TOGGLE_MAX_AGE_MS = 20_000L

        /** Typing is bursty: one content search per pause, the figure the other pages use. */
        private const val CONTENT_SEARCH_DEBOUNCE_MS = 250L

        /**
         * How many recordings the background draw pass covers per reload.
         *
         * Five, not thirty. The first attempt at this swept the whole visible library and cost
         * minutes of sustained codec time on a phone doing nothing else — because drawing a
         * recording means decoding every sample of it, and a library is hours of audio.
         *
         * Five is what someone plausibly opens in the moments after the list appears. Everything
         * else keeps the behaviour it always had: drawn on demand, cached forever after, with a
         * resting line rather than a spinner in the meantime.
         */
        private const val WAVEFORM_PRECOMPUTE_LIMIT = 5


        /**
         * Whether the release note is due: only right after an update, and only once per version.
         *
         * Keyed on the version it was last shown for rather than a boolean, so the note returns for
         * the NEXT release without needing a new flag each time — the mistake the previous per-feature
         * flags made, where every new feature meant another preference.
         */
        fun isWhatsNewDue(
            justUpdated: Boolean,
            currentVersion: String,
            seenForVersion: String?,
        ): Boolean = justUpdated && seenForVersion != currentVersion
    }
}
