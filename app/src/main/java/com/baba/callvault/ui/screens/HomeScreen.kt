/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.system.permissions.GrantObservations
import com.baba.callvault.system.updates.UpdateDownloadNetwork
import com.baba.callvault.system.updates.UpdateWait
import com.baba.callvault.ui.common.CallShareSheet
import com.baba.callvault.ui.common.MobileDataDownloadDialog
import com.baba.callvault.data.share.ShareableCalls
import com.baba.callvault.data.share.ShareableCall
import com.baba.callvault.data.share.SharePart
import com.baba.callvault.transcription.cloud.CloudEndpoint
import com.baba.callvault.transcription.TranscriptionStops
import com.baba.callvault.ui.common.TranscribeAgainDialog
import com.baba.callvault.data.transcripts.TranscribeAgain
import com.baba.callvault.transcription.TranscriptionRouting
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.system.openDeveloperSettings
import com.baba.callvault.system.storage.UnstarGuard
import com.baba.callvault.ui.common.CvPullToRefresh
import com.baba.callvault.ui.common.bodyFor
import androidx.compose.foundation.lazy.itemsIndexed
import com.baba.callvault.data.calls.CallHistory
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.ShellGrantGate
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import com.baba.callvault.system.PersistentFolderPickerContract
import com.baba.callvault.data.recordings.DeviceFolderRescan
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Surface
import com.baba.callvault.system.openWirelessDebugging
import com.baba.callvault.data.merge.MergeCandidates
import com.baba.callvault.data.merge.MergeFailure
import com.baba.callvault.data.settings.FreezeTapRequests
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.recordings.AudioImport
import com.baba.callvault.data.recordings.ContactsChanges
import com.baba.callvault.data.recordings.DeleteScope
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingSelection
import com.baba.callvault.system.openKofi
import com.baba.callvault.system.openTelegramGroup
import com.baba.callvault.ui.common.DeleteScopeStateSaver
import com.baba.callvault.ui.common.M3DropdownField
import com.baba.callvault.ui.common.OptionItem
import com.baba.callvault.ui.common.TranscribeRequest
import com.baba.callvault.ui.common.TranscribeRequestStateSaver
import com.baba.callvault.ui.common.UriSetStateSaver
import com.baba.callvault.ui.common.formatByteSize
import com.baba.callvault.ui.common.SupportDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.baba.callvault.ui.common.ReleaseHighlight
import com.baba.callvault.ui.common.ReleaseHighlights
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.CallSplit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import com.baba.callvault.ui.common.OfflineDialogMode
import com.baba.callvault.ui.common.OfflineRecordingDialog
import com.baba.callvault.data.ChannelMap
import com.baba.callvault.data.SpeakerNames
import com.baba.callvault.data.transcripts.CallFamily
import com.baba.callvault.data.transcripts.SpeakerTurnsRepository
import com.baba.callvault.data.transcripts.LibraryCounts
import com.baba.callvault.data.transcripts.SummariesPage
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.transcripts.LibraryLabels
import com.baba.callvault.data.transcripts.TranscriptRepository
import com.baba.callvault.data.transcripts.TranscriptsPage
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.data.waveform.WaveformDrawWorker
import com.baba.callvault.data.transcripts.TranscriptStatus
import com.baba.callvault.ui.common.TranscriptActionButton
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.LongTranscriptionWarning
import com.baba.callvault.transcription.TranscriptionEstimate
import com.baba.callvault.ui.common.ImportedBadge
import com.baba.callvault.ui.common.RecordingLabel
import com.baba.callvault.ui.common.TranscribeConfirmDialog
import com.baba.callvault.ui.common.TranscribeLanguageDialog
import androidx.work.WorkManager
import com.baba.callvault.summary.SummaryScheduler
import com.baba.callvault.ui.common.rememberSummaryState
import com.baba.callvault.ui.common.TranscribingPill
import com.baba.callvault.ui.common.formatEstimate
import com.baba.callvault.ui.common.longCallLine
import com.baba.callvault.ui.common.TranscribingSheet
import com.baba.callvault.ui.common.rememberTranscribingDisplay
import com.baba.callvault.ui.common.rememberTranscribingPillState
import com.baba.callvault.ui.common.SearchLine
import com.baba.callvault.ui.common.rememberPageSearch
import com.baba.callvault.ui.common.MergeCallsDialog
import com.baba.callvault.ui.common.UnMergeDialog
import com.baba.callvault.ui.common.MergeProgressState
import com.baba.callvault.data.transcripts.export.ExportParts
import com.baba.callvault.ui.common.DeleteAction
import com.baba.callvault.ui.common.DeleteCopiesDialog
import com.baba.callvault.ui.common.ListPlayback
import com.baba.callvault.ui.common.ListSeekBar
import com.baba.callvault.ui.common.TranscriptNeighbour
import com.baba.callvault.ui.common.TranscriptNeighbours
import com.baba.callvault.ui.common.rememberSpokenPositionMs
import androidx.compose.ui.layout.layout
import com.baba.callvault.ui.common.DeleteRecordingDialog
import com.baba.callvault.ui.common.TrashAwareDelete
import com.baba.callvault.ui.common.TrashAwareDeleteCopies
import com.baba.callvault.ui.common.SeekBar
import com.baba.callvault.ui.common.TranscriptPresentation
import com.baba.callvault.ui.common.TranscriptView
import com.baba.callvault.system.copyToClipboard
import com.baba.callvault.system.sharePlainText
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baba.callvault.ui.common.CallOriginBadge
import androidx.compose.foundation.Image
import androidx.compose.material.icons.filled.Groups
import com.baba.callvault.R
import androidx.compose.foundation.layout.FlowRow
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.ContactsContract
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.Call
import com.baba.callvault.ui.common.AppLogoBadge
import com.baba.callvault.ui.common.ContactPhotos
import com.baba.callvault.ui.common.RecordingCardLogic
import com.baba.callvault.system.health.AppStopHistory
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.system.storage.CutOffRescuePolicy
import com.baba.callvault.utils.DeviceInfo
import com.baba.callvault.system.shareTranscriptFile
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.FlagRepository
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.export.TranscriptExportFile
import com.baba.callvault.data.transcripts.export.TranscriptExport
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.health.FailedCallWording
import com.baba.callvault.data.health.OneSidedKind
import com.baba.callvault.data.health.Prerequisite
import com.baba.callvault.data.health.SetupHealth
import com.baba.callvault.data.health.isProblem
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.common.CvPrimaryButton
import com.baba.callvault.ui.common.CvSecondaryButton
import com.baba.callvault.ui.common.CvScaffold
import com.baba.callvault.ui.common.CvStatusPill
import com.baba.callvault.ui.common.CvTone
import com.baba.callvault.ui.common.rememberExportLabels
import com.baba.callvault.ui.common.LibrarySelectionStateSaver
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.ui.navigation.LibrarySelection
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.ui.viewmodels.AppFilterOption
import com.baba.callvault.ui.viewmodels.HomeListing
import com.baba.callvault.ui.viewmodels.HomeViewModel
import com.baba.callvault.ui.viewmodels.HomeViewModel.DirectionFilter
import com.baba.callvault.ui.viewmodels.HomeViewModel.RecordingSort
import com.baba.callvault.ui.viewmodels.HomeViewModel.SourceFilter
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
import com.baba.callvault.ui.viewmodels.RecordingsEmptyState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import com.baba.callvault.ui.common.messageRes
import androidx.compose.ui.platform.LocalResources

/**
 * Home, once onboarding and the setup wizard are complete: **the shell that holds every section**,
 * and the two things that may be open in place of one — a recording, or a transcript being read.
 *
 * ## Why one composable and not four
 *
 * [section] chooses what is drawn, but everything that would be lost by drawing something else is
 * held here, above the choice. That is the whole reason this is a shell rather than four screens the
 * router swaps between: a section switch that composed and decomposed screens would take the open
 * recording, the scroll position, the selection and every other saved field with it — exactly the
 * loss that issue #27 reported for a rotation, and then three times over, once per section.
 * `rememberSaveable` does not help there: it restores across an Activity recreation, not across a
 * subtree leaving composition for good.
 *
 * The same holds for the transcript being read: it replaces the section rather than sitting over it,
 * so which transcript that is, and the one playback controller behind it, are held here too. There
 * is exactly one [HomeViewModel] for the whole shell precisely so that a section, a recording and a
 * transcript can never each own a player.
 *
 * So the state placement is deliberate, and each field below says which it is:
 *  - **shell** — outlives every section switch (the open recording, the dialogs, the selection),
 *  - **section** — belongs to one section but is hoisted here for the same reason (each list's
 *    scroll position),
 *  - **row** — lives in the row that owns it, and is nowhere near this file.
 *
 * The dialogs and sheets are kept OUT of every section's scaffold, at the bottom of this function.
 * A scaffold is not composed while a recording is open, so a confirmation raised from the playback
 * screen was queued invisibly and only appeared once the user went back to the list — which is how
 * it was found. The same now holds per section: a dialog raised anywhere is drawn whatever section
 * is showing.
 *
 * @param section        Which section to draw. Owned by the router, so that back and the stored
 *                       "reopen where you were" have one place to be decided.
 * @param onSelectSection Navigates to another section; the router persists it.
 * @param onOpenSettings Opens the Settings panel, which slides over whatever section is showing.
 * @param openRecording  A recording to land on, sent in from outside the app (the share target's
 *                       Open button). Null means nothing was asked for.
 * @param onOpenRecordingHandled Acknowledges [openRecording], so one request navigates once.
 * @param openTranscript A transcript to open the reading view on, sent in from outside the app (the
 *                       "transcript ready" notification). Null means nothing was asked for.
 * @param onOpenTranscriptHandled Acknowledges [openTranscript], so one request navigates once.
 * @param modifier       Optional layout modifier.
 * @param viewModel      The Home "Brain"; defaults to a [viewModel]-scoped [HomeViewModel]. One
 *                       instance for the whole shell, so there is exactly one playback controller
 *                       and two sections can never each own a player.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    section: HomeSection,
    onSelectSection: (HomeSection) -> Unit,
    onOpenSettings: () -> Unit,
    /** Opens the repair form: the list of what is off, with Required or Optional on each (G08-B). */
    onOpenRepairForm: () -> Unit = {},
    /** The Settings page is open over Home: dialogs that are not urgent wait until it closes. */
    isCoveredBySettings: Boolean = false,
    openRecording: String? = null,
    onOpenRecordingHandled: () -> Unit = {},
    openTranscript: String? = null,
    onOpenTranscriptHandled: () -> Unit = {},
    /** #539: opens the Trash screen (Recordings ⋮ → Trash). */
    onOpenTrash: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = viewModel()
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    // Where the Telegram invite currently lives. Read once and held, so the long-press moves it under
    // the user's finger instead of on the next recomposition that happens to come along.
    val preferences = remember(context) { AppPreferences(context) }
    var communityTucked by rememberSaveable { mutableStateOf(preferences.isCommunityTucked()) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // The list, its empty card, the filter options and the "All calls" rows: built off the main thread, read here as plain values (N2-126).
    val listing by viewModel.listing.collectAsStateWithLifecycle()

    /**
     * Every file the app can resolve a name to, including the transcribe-only imports the recordings
     * list deliberately never shows.
     *
     * `uiState.recordings` is the RECORDINGS LIST and nothing else; a transcribe-only import is kept
     * out of it on purpose (see [HomeViewModel.HomeUiState.transcribeOnly]). Everything that has to
     * work on a file by name regardless of which list it belongs to — the length and estimate before
     * a run, the player, the Transcripts page's join, a dialog's title — asks this instead. Looking
     * such a file up in `recordings` would silently find nothing, which is a transcription started
     * with no length check and a dialog headed with a raw file name.
     */
    val libraryRecordings = remember(uiState.recordings, uiState.transcribeOnly) {
        uiState.recordings + uiState.transcribeOnly
    }
    // What each recording was last called, for a library row whose recording is not in the list
    // yet — the list is a scan with a contact lookup per file, and for the seconds it takes on a
    // cold start a row titled by its file name reads as a date and time.
    val libraryLabels by remember { LibraryLabels.observe(context) }.collectAsStateWithLifecycle(initialValue = emptyMap())

    /**
     * What a library row is called, the same way every list and dialog names the same call.
     *
     * `forName` rather than the raw name when there is no catalog row, because a transcript can
     * outlive its recording — every finished "Transcribe only" import does — and the raw name is
     * three lines of stamp and marker where the row that opened it said "PTT-20260916-WA0007".
     */
    val libraryTitleOf: (String) -> String = { displayName ->
        RecordingLabel.of(libraryRecordings.firstOrNull { it.displayName == displayName })
            ?: RecordingLabel.forName(displayName)
    }

    // Resolved in composition because that is the only place they can be: a row's Share and Save
    // run from a click, outside composition, where stringResource cannot be called. Without them a
    // shared transcript would name its two sides in English on a phone set to anything else, and a
    // Markdown export would write its headings in English under a screen showing them translated —
    // the defect the reading view's own export already records.
    val librarySpeakerLabels = rememberLibrarySpeakerLabels()
    val libraryExportLabels = rememberExportLabels()

    val playback by viewModel.playback.collectAsStateWithLifecycle()
    val isPullRefreshing by viewModel.isPullRefreshing.collectAsStateWithLifecycle()

    // Two separate flags, not one: the chooser is opened by the user tapping Support, the appeal
    // arrives on its own after a release note. Sharing a flag would let dismissing one suppress the
    // other in the same session.
    var showSupport by rememberSaveable { mutableStateOf(false) }
    var showSupportAppeal by rememberSaveable { mutableStateOf(false) }

    // Multi-selection, keyed by each row's primary Uri. Empty means normal browsing; the moment it
    // holds anything the screen is in selection mode, so there is no second flag to keep in step.
    var selection by rememberSaveable(stateSaver = UriSetStateSaver) {
        mutableStateOf<Set<Uri>>(emptySet())
    }
    var showBulkDelete by rememberSaveable { mutableStateOf(false) }

    // Transcript state for the rows currently listed — scoped to those names rather than the whole
    // table, because Home lists years of calls and only a handful of icons are ever on screen.
    val listedNames = listing.rows.map { it.displayName }
    val transcriptStatuses by remember(listedNames) {
        TranscriptRepository.statusesFor(context, listedNames)
    }.collectAsStateWithLifecycle(initialValue = emptyMap())

    /** Which recording's transcript is open **as a sheet**, over the list or the playback screen. */
    var transcriptFor by rememberSaveable { mutableStateOf<String?>(null) }

    /**
     * Which recording's transcript is open **as a page**, or null.
     *
     * A second field rather than a flag beside [transcriptFor], because the two differ in more than
     * how they are drawn: a sheet sits over a list that still shows the playing row, and a page
     * replaces the section entirely, so leaving one keeps the audio and leaving the other must stop
     * it. Keeping them apart means neither host can be reached with the other's rules.
     *
     * SHELL state, and saveable for the reason [playbackFor] is: rotation recreates the Activity, and
     * a plain `remember` would drop the reader back on the list having lost their place — and, worse,
     * would leave the recording playing with nothing on screen owning it, which is issue #27 exactly.
     *
     * Deliberately NOT part of the persisted "reopen where you were" section. A section is a place;
     * this is a place *plus a recording*, and reopening the app onto a transcript whose recording a
     * retention sweep deleted overnight would be a blank page with nothing to go back to.
     */
    var readingFor by rememberSaveable { mutableStateOf<String?>(null) }

    // Which list the reader came from. The page is the same either way, but the emphasis is not: a
    // summary tapped on the Summaries page must not open as a one-line strip above someone else's
    // words, which is what it did the first time this page was built.
    var readingFromSummary by rememberSaveable { mutableStateOf(false) }

    // The list the open transcript came from, in the order the user saw it, for the Previous / Next
    // cards (#27). Taken once at the tap; empty where there is no list to walk (a recording's own
    // screen, a notification), which hides the cards.
    var readingOrder by rememberSaveable { mutableStateOf(ArrayList<String>()) }

    /** Which recording's transcript is awaiting a delete confirmation, or null. */
    var deleteTranscriptFor by rememberSaveable { mutableStateOf<String?>(null) }

    /**
     * Which transcript to reopen if the delete is cancelled.
     *
     * The sheet is closed before the confirmation so the dialog does not sit on top of the text it
     * is asking about — but a cancelled delete then left the reader back at the list, having lost
     * their place for saying no.
     */
    var reopenTranscriptAfterDelete by rememberSaveable { mutableStateOf<String?>(null) }

    /**
     * Which recording is open on the playback screen, or null for the list.
     *
     * Saveable, not remembered. Rotation recreates the Activity, and a plain `remember` came back as
     * null — which closed whatever the user was listening to and dropped them at the top of the list
     * (issue #27). It also broke an invariant: leaving this screen by hand goes through
     * `closePlayback`, which stops the audio, whereas rotation only reset the field, so playback
     * carried on with nothing on screen owning it. Restoring the name fixes both — the screen comes
     * back, and the audio it belongs to is on it again.
     */
    var playbackFor by rememberSaveable { mutableStateOf<String?>(null) }
    // "Share a part": the recording being clipped, and where to open the selection (-1 = the whole call).
    var clipFor by rememberSaveable { mutableStateOf<String?>(null) }
    var clipFromMs by rememberSaveable { mutableStateOf(-1L) }
    // SECTION state, hoisted deliberately — one per list, all of them above the section switch.
    // Each list leaves composition twice over: while a recording is open (`playbackFor == null`
    // below) and whenever another section is showing. Remembered inside, someone who scrolled to the
    // hundredth call and opened it came back to the top of the list; hoisted, their place survives
    // both, and a rotation besides (rememberLazyListState is itself saveable).
    val listState = rememberLazyListState()
    // "All calls" has its own place: it used to share listState with Recordings, so switching view (now a
    // swipe) while scrolled kept the other list's anchor (review C183).
    val callsListState = rememberLazyListState()
    // Back to the top of the recordings list when the USER changes what it shows (search, filters, sort),
    // not on a background reload, a refresh or a rotation: the key is compared with the one last seen, and a
    // fresh composition starts from the current key, so only a real change scrolls.
    val listingKey = listOf(
        uiState.contactQuery, uiState.sourceFilter, uiState.directionFilter, uiState.dateFilter,
        uiState.tagFilter, uiState.favouritesOnly, uiState.sortOrder, uiState.appFilter,
    )
    val lastListingKey = remember { mutableStateOf(listingKey) }
    LaunchedEffect(listingKey) {
        if (listingKey != lastListingKey.value) {
            lastListingKey.value = listingKey
            listState.scrollToItem(0)
        }
    }
    val hubGridState = rememberLazyGridState()
    val transcriptsListState = rememberLazyListState()
    val summariesListState = rememberLazyListState()
    // DELIBERATELY NOT saveable, unlike the rest of this block. A merge runs in `mergeScope`, a
    // rememberCoroutineScope, so rotation already cancels it half-done — that is a real bug, and a
    // bigger one than #27, but its fix is to hoist the merge into the ViewModel, not to restore its
    // dialog. Restoring these would put a merge dialog back on screen for an operation that no
    // longer exists, and offer to re-run it over recordings that may already be partly merged.
    // Leaving them to reset is the honest behaviour until the merge itself outlives the Activity.
    var mergeFor by remember { mutableStateOf<RecordingItem?>(null) }
    var unMergeFor by remember { mutableStateOf<RecordingItem?>(null) }
    // An unstar the next clean-up would turn into a deletion waits here for the user's answer (BabApps #426).
    var unstarAsk by remember { mutableStateOf<UnstarGuard.Ask?>(null) }
    var unMergeLabels by remember { mutableStateOf<List<String>>(emptyList()) }
    // Non-null while a merge or un-merge is running or has just finished.
    var mergeProgress by remember { mutableStateOf<MergeProgressState?>(null) }
    // Which recordings were made by merging, fetched once for the whole list rather than per row.
    var mergedCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    /** The recording whose delete is awaiting confirmation, raised from the playback screen. */
    var confirmDeleteFor by rememberSaveable { mutableStateOf<String?>(null) }

    /** Whether the search-across-transcripts sheet is open. */

    /** What transcription is doing right now, for the pill beside the title. Hidden when idle. */
    val transcribing by rememberTranscribingPillState()

    // whisper only reports at chunk boundaries, so the raw figure sits still for long stretches —
    // long enough to read as a hang. The gaps are filled by the run itself, which is what keeps the
    // figure steady across a rotation (issue #34); this only holds it at 100 when a run finishes.
    val transcribingShown = rememberTranscribingDisplay(transcribing)
    var showTranscribingSheet by rememberSaveable { mutableStateOf(false) }

    val transcriptScope = rememberCoroutineScope()
    // One question at a time: a tap while a dialog is open is ignored, and an ask that lands while another is open
    // (two checks racing) is answered "kept starred" and logged, so no star changes without the user's answer.
    val offerUnstarAsk: (UnstarGuard.Ask) -> Unit = { ask ->
        if (unstarAsk == null) unstarAsk = ask
        else transcriptScope.launch { UnstarGuard.keepStarred(context, ask) }
    }
    val mergeScope = rememberCoroutineScope()
    val listScope = rememberCoroutineScope()

    // The one Share sheet. Every page's Share opens it (Share a part keeps its own screen), with the page's own
    // part ticked: the recording on Recordings and the playback page, the transcript on Transcripts and the
    // reading view, the summary on Summaries. See CallSharePlan.
    var shareRequest by remember { mutableStateOf<CallShareRequest?>(null) }
    val shareWords = rememberShareWords()
    shareRequest?.let { request ->
        val calls by produceState<List<ShareableCall>?>(null, request) {
            value = ShareableCalls.load(context, request.names, libraryTitleOf) { name ->
                libraryRecordings.firstOrNull { it.displayName == name }?.let(RecordingSelection::shareUriOf)
            }
        }
        CallShareSheet(
            calls = calls,
            start = request.start,
            onDismiss = { shareRequest = null },
            onShare = { ticks, count ->
                val picked = calls ?: return@CallShareSheet
                shareRequest = null
                // Over the budget only the first N go; the rest stay selected, so "then the rest" is one more tap (N2-106).
                if (count < picked.size) request.keepSelected(picked.drop(count).map { it.displayName }.toSet())
                transcriptScope.launch {
                    shareCalls(context, picked.take(count), ticks, request.subject, shareWords, librarySpeakerLabels, libraryExportLabels)
                }
            },
        )
    }
    val openShareKeeping: (List<String>, SharePart, String, (Set<String>) -> Unit) -> Unit = { names, start, subject, keepSelected ->
        if (names.isNotEmpty()) shareRequest = CallShareRequest(names, start, subject, keepSelected)
    }
    val openShare: (List<String>, SharePart, String) -> Unit = { names, start, subject -> openShareKeeping(names, start, subject) { } }

    /** The summary whose delete is awaiting confirmation, raised from a Summaries row's menu. */
    var deleteSummaryFor by rememberSaveable { mutableStateOf<String?>(null) }

    /**
     * The rows picked on Transcripts or Summaries, and which of the two they were picked on.
     *
     * In the shell, above the section switch, with every other piece of restorable screen state and
     * for the same reason: a section change composes and decomposes only the section's own
     * rendering, so anything held inside one is thrown away by a visit to another. The section
     * travels WITH the names rather than being cleared by an effect — see [LibrarySelection] for why
     * a bare set of names cannot safely cross between two lists that overlap.
     */
    var librarySelection by rememberSaveable(stateSaver = LibrarySelectionStateSaver) {
        mutableStateOf(LibrarySelection.EMPTY)
    }
    /** True while a bulk delete over [librarySelection] is awaiting its confirmation. */
    var showLibraryBulkDelete by rememberSaveable { mutableStateOf(false) }

    // Back leaves selection rather than the page — the same rule the recordings list follows, and
    // without it the only way out of a selection would be to act on it. Registered beside that one,
    // so the reading view's own handler (composed later) still outranks both.
    BackHandler(enabled = librarySelection.active) {
        librarySelection = LibrarySelection.EMPTY
    }

    // A text delete's result (G11-A2 §2.3, L4): shown once, on return too, and only then is the selection cleared, keeping
    // any row that could not be deleted.
    val textDeleteResults by LibraryTextDeleter.results.collectAsStateWithLifecycle()
    LaunchedEffect(textDeleteResults) {
        // Oldest first; marking it seen re-runs this effect for the next one, so none is lost (review r1 LOW).
        val result = textDeleteResults.firstOrNull() ?: return@LaunchedEffect
        librarySelection = librarySelection.withoutNames(result.deleted)
        // #539: a text TRASH is told by the "Moved to trash · Undo" snackbar; a failure in it is still told here.
        val toTrash = TextTrashUndo.finished(result)
        if (!toTrash || result.failed.isNotEmpty()) Toast.makeText(context, textDeleteMessage(context, result), Toast.LENGTH_LONG).show()
        LibraryTextDeleter.markSeen(result.seq)
    }

    /** Raised when transcription is asked for but the model it needs is not installed. */
    var showModelMissing by rememberSaveable { mutableStateOf(false) }

    /** The transcripts a "Transcribe again" (#72) is being confirmed for; null when its dialog is closed. */
    var transcribeAgainFor by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }

    /**
     * Opens the "Transcribe again" dialog for [names], keeping only those whose recording is still here to be
     * heard again. With no engine ready (no model, no service set up) it says so, like every other entry point.
     */
    val openTranscribeAgain: (List<String>) -> Unit = { names ->
        val withAudio = names.filter { name -> libraryRecordings.any { it.displayName == name } }
        when {
            withAudio.isEmpty() -> Unit
            TranscriptionRouting.readyServices(context).isEmpty() -> showModelMissing = true
            else -> transcribeAgainFor = ArrayList(withAudio)
        }
    }

    /**
     * Multi-select for one library page, wired to the shell's single piece of state.
     *
     * Built per section rather than once, so the toggle, the share and the delete all name the page
     * they were drawn on and a callback cannot be handed to the wrong list.
     */
    val librarySelectionFor: @Composable (HomeSection, LibraryRowActions.Page, Set<String>) -> LibrarySelectionUi =
        { section, page, visibleSelectable ->
            val sectionTitle = stringResource(
                if (page == LibraryRowActions.Page.Transcripts) R.string.home_transcripts_title
                else R.string.home_summaries_title
            )
            // True only when every visible, selectable row is already picked — so the Select-all row
            // flips to "Deselect all". Keyed to the visible set, so filtering down does not read as "all".
            val allSelectedHere = visibleSelectable.isNotEmpty() &&
                librarySelection.on(section).containsAll(visibleSelectable)
            LibrarySelectionUi(
                selected = librarySelection.on(section),
                onToggle = { name -> librarySelection = librarySelection.toggled(section, name) },
                onClear = { librarySelection = LibrarySelection.EMPTY },
                // The Select-all row's tap: pick every visible row, or — when all are already picked —
                // clear to nothing WITHOUT leaving selection mode (an empty set that stays active).
                onSelectAll = {
                    librarySelection = librarySelection.selectedAll(
                        section, if (allSelectedHere) emptySet() else visibleSelectable
                    )
                },
                allSelected = allSelectedHere,
                active = librarySelection.activeOn(section),
                onShare = {
                    val picked = librarySelection.on(section).toList()
                    // Cleared before the chooser, not after it: the share sheet is another app's
                    // window and may be dismissed, backgrounded or never answered, and coming back
                    // to a page still holding a selection with a delete button over it is the worse
                    // of the two ways to be wrong.
                    librarySelection = LibrarySelection.EMPTY
                    val pageSection = section
                    openShareKeeping(picked, page.sharePart, sectionTitle) { rest ->
                        librarySelection = LibrarySelection(section = pageSection, names = rest)
                    }
                },
                onDelete = { showLibraryBulkDelete = true },
                onTranscribeAgain = if (page == LibraryRowActions.Page.Transcripts) {
                    {
                        val picked = librarySelection.on(section).toList()
                        librarySelection = LibrarySelection.EMPTY
                        openTranscribeAgain(picked)
                    }
                } else null,
            )
        }

    LaunchedEffect(uiState.recordings.size) { mergedCounts = viewModel.mergedCounts() }

    // The one-time "update available" popup. Held in local state so marking it seen (which clears the
    // VM flag) does not yank the open dialog out from under the user; the VM persists "shown" once per
    // version, so it never reappears for the same release. The dashboard banner stays regardless.
    var updatePrompt by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(uiState.updatePopupTag) {
        val tag = uiState.updatePopupTag ?: return@LaunchedEffect
        updatePrompt = tag
        viewModel.markUpdatePopupSeen(tag)
    }
    unstarAsk?.let { ask ->
        UnstarDialog(
            ask = ask,
            onKeep = {
                unstarAsk = null
                transcriptScope.launch { UnstarGuard.keepStarred(context, ask) }
            },
            onUnstar = {
                unstarAsk = null
                transcriptScope.launch { UnstarGuard.confirmUnstar(context, ask) }
            },
        )
    }
    val deleteOutcome by viewModel.deleteOutcome.collectAsStateWithLifecycle()
    // BabApps #557: "Choose folder" for a device copy whose own folder cannot be read; the picker opens at that folder when it can.
    val deleteFolderPicker = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { picked ->
        if (picked != null) viewModel.regrantDeleteFolder(picked) // cancelled: the dialog stays as it was
    }
    deleteOutcome?.let { outcome ->
        // A copy the provider refused to delete: the recording and its notes are kept, and Retry tries that copy again.
        val unreadable = outcome.survivors.filter { it.folderUnreadable }
        val retryable = outcome.survivors.any { !it.folderUnreadable }
        AlertDialog(
            onDismissRequest = viewModel::dismissDeleteOutcome,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // A copy the provider REFUSED, one it could not be asked about, and one whose folder cannot be read are different
                    // states, with different words.
                    fun has(kind: RecordingDeleter.CopyKind, unknown: Boolean) =
                        outcome.survivors.any { it.kind == kind && it.unknown == unknown && !it.folderUnreadable }
                    if (has(RecordingDeleter.CopyKind.DRIVE, false)) Text(stringResource(R.string.delete_drive_copy_failed))
                    if (has(RecordingDeleter.CopyKind.DRIVE, true)) Text(stringResource(R.string.delete_drive_copy_unreachable))
                    if (has(RecordingDeleter.CopyKind.DEVICE, false)) Text(stringResource(R.string.delete_device_copy_failed))
                    if (has(RecordingDeleter.CopyKind.DEVICE, true)) Text(stringResource(R.string.delete_device_copy_unreachable))
                    if (unreadable.isNotEmpty()) Text(stringResource(R.string.delete_device_folder_unreadable))
                    if (outcome.failed) Text(stringResource(R.string.delete_failed_generic))
                }
            },
            // Retry only where a copy is left to retry; a copy whose folder cannot be read gets "Choose folder" instead (Retry would
            // fail the same way until access is given back). A failed clean-up is finished by the app itself at its next start.
            confirmButton = {
                Row {
                    if (unreadable.isNotEmpty()) {
                        val initial = DeviceFolderRescan.treeOf(unreadable.first().uri)
                        TextButton(onClick = { deleteFolderPicker.launch(initial) }) { Text(stringResource(R.string.delete_choose_folder)) }
                    }
                    if (retryable) TextButton(onClick = viewModel::retryDelete) { Text(stringResource(R.string.delete_retry)) }
                    if (outcome.survivors.isEmpty()) TextButton(onClick = viewModel::dismissDeleteOutcome) { Text(stringResource(R.string.general_ok)) }
                }
            },
            dismissButton = if (outcome.survivors.isNotEmpty()) {
                { TextButton(onClick = viewModel::dismissDeleteOutcome) { Text(stringResource(R.string.general_ok)) } }
            } else null,
        )
    }
    uiState.updateAsk?.let { ask ->
        val sizeContext = LocalContext.current
        MobileDataDownloadDialog(
            bodyText = ask.remaining?.let { stringResource(R.string.update_mobile_data_body, android.text.format.Formatter.formatShortFileSize(sizeContext, it)) }
                ?: stringResource(R.string.update_mobile_data_body_no_size),
            onWaitForWifi = { viewModel.answerUpdateAsk(UpdateDownloadNetwork.WIFI_ONLY) },
            onUseMobileData = { viewModel.answerUpdateAsk(UpdateDownloadNetwork.ANY) },
            onDismiss = { viewModel.answerUpdateAsk(null) }
        )
    }
    updatePrompt?.let { tag ->
        AlertDialog(
            onDismissRequest = { updatePrompt = null },
            title = { Text(stringResource(R.string.update_popup_title, tag.removePrefix("v"))) },
            text = { Text(stringResource(R.string.update_popup_text)) },
            confirmButton = {
                TextButton(onClick = { updatePrompt = null; viewModel.requestUpdateInstall() }) {
                    Text(stringResource(R.string.update_popup_update_now))
                }
            },
            dismissButton = {
                TextButton(onClick = { updatePrompt = null }) {
                    Text(stringResource(R.string.update_popup_later))
                }
            },
        )
    }

    /**
     * The SAF picker for an audio file to import.
     *
     * `OpenDocument`, filtered by [IMPORT_MIME_FILTER], and **no permission is declared or asked
     * for**. SAF
     * hands back a URI for the one file the user chose and nothing else; `READ_MEDIA_AUDIO` would
     * let a call recorder read every audio file on the phone, which is indefensible on its own terms
     * and would be flagged on F-Droid besides.
     *
     * The work runs in the ViewModel, not here — see [HomeViewModel.importAudio] for why a rotation
     * must not be able to cancel it.
     */
    /**
     * Which of the two answers the user tapped, held across the picker.
     *
     * The picker is another app's Activity, so this process can be killed while it is up — hence
     * `rememberSaveable`. A lost answer would be worse than a lost tap: the default is Keep, so a
     * file chosen under "Transcribe only" would silently land in Recordings and never be deleted.
     */
    var pendingImportTranscribeOnly by rememberSaveable { mutableStateOf(false) }

    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            viewModel.importAudio(
                it,
                if (pendingImportTranscribeOnly) ImportedRecording.Kind.TRANSCRIBE_ONLY
                else ImportedRecording.Kind.KEEP,
            )
        }
    }

    /**
     * A just-imported recording waiting for the list to catch up, so it can be opened on arrival.
     *
     * The catalog write and the list reload are two steps, and setting [playbackFor] straight away
     * would find no row and reset itself — the screen already guards against opening a recording
     * that is not there. So the name is held until the refreshed list contains it.
     *
     * A plain `remember`: this is a hand-off between two moments of the same interaction, and a
     * pending open restored after the process was killed would open a recording the user chose
     * before lunch.
     */
    var openWhenListed by remember { mutableStateOf<String?>(null) }
    /**
     * A just-imported file waiting for the list to catch up, so its transcription can be started.
     *
     * Both answers on the import card end in a transcription, and starting one needs the file's
     * LENGTH for the estimate, which is read from the catalogued row. Firing before the reload would
     * find no row and quote no estimate.
     */
    var transcribeWhenListed by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(uiState.importedName) {
        uiState.importedName?.let { name ->
            // Only a kept import has a row in Recordings to open. A transcribe-only one is
            // deliberately not there, and opening its playback screen over the language dialog
            // would be the app showing someone the audio they just said they did not want.
            if (!ImportedRecording.isTranscribeOnly(name)) openWhenListed = name
            transcribeWhenListed = name
            viewModel.importShown()
        }
    }
    // A recording named from outside the app — the share target's Open button — joins the same
    // queue, rather than setting playbackFor directly. A cold start arrives here before the first
    // list pass has finished, so the row is not there yet and opening it would find nothing and
    // reset itself. The section moves too: landing on the recording while the app still says it is
    // showing Summaries would leave back returning to a page that never mentioned this file.
    LaunchedEffect(openRecording) {
        val requested = openRecording ?: return@LaunchedEffect
        onSelectSection(HomeSection.Recordings)
        openWhenListed = requested
        onOpenRecordingHandled()
    }

    // A transcript named from outside the app — the "transcript ready" notification. Straight to the
    // reading view rather than through a list: the page reads from the transcripts database and needs
    // no catalog row, so unlike a recording there is nothing to wait for — and for the case this
    // exists for, a finished "Transcribe only" import, there will never BE a catalog row to wait for.
    //
    // playbackFor is cleared because the reading view is only drawn when no recording is open (see
    // readingPresentation): without this, a tap arriving while the user had left a recording open
    // would draw the transcript as a sheet over that other recording's screen.
    LaunchedEffect(openTranscript) {
        val requested = openTranscript ?: return@LaunchedEffect
        onSelectSection(HomeSection.Transcripts)
        playbackFor = null
        readingFromSummary = false
        readingOrder = ArrayList()
        readingFor = requested
        onOpenTranscriptHandled()
    }

    LaunchedEffect(openWhenListed, libraryRecordings) {
        val pending = openWhenListed ?: return@LaunchedEffect
        // The combined list: a transcribe-only import is never in uiState.recordings, so waiting
        // for it there would wait for ever and its screen would never open.
        if (libraryRecordings.any { it.displayName == pending }) {
            // Its own screen, which is where the file's length, its player and Transcribe all are.
            // A toast saying "imported" would be the app telling the user something happened
            // somewhere else; this shows them the thing itself.
            playbackFor = pending
            openWhenListed = null
        }
    }

    /** The recording awaiting a "this will take N minutes" confirmation, with the language picked for
     *  it (null = use the setting), or null when nothing is waiting. */
    var confirmTranscribe by rememberSaveable(stateSaver = TranscribeRequestStateSaver) {
        mutableStateOf<TranscribeRequest?>(null)
    }

    /** The Drive-only call whose download the user is being asked about (G10 §7.5, F2), pinned to what was shown; null when none. */
    var confirmDriveOnly by rememberSaveable(stateSaver = com.baba.callvault.ui.common.DriveOnlyPinnedSaver) {
        mutableStateOf<com.baba.callvault.transcription.DriveOnlyTap.Pinned?>(null)
    }

    /** The recording awaiting a "which language?" answer, or null. Only ever set when the user has
     *  turned that ask on; see AppPreferences.getTranscriptionAskLanguage. */
    var askLanguageFor by rememberSaveable { mutableStateOf<String?>(null) }


    /** Enqueues without asking. retry() clears the row and enqueues; clearing nothing is a no-op, so
     *  it serves a first transcription, a retry and "transcribe again" alike — and the queue skips
     *  FAILED and DONE rows, so leaving the row in place would make the tap do nothing. */
    val enqueueTranscription: (String, String?) -> Unit = { displayName, language ->
        // On the process scope (review r1 L1): a rotation between the row reset and the enqueue never leaves a QUEUED row with no work.
        val app = context.applicationContext
        com.baba.callvault.data.UserWrites.launchDurable(com.baba.callvault.data.UserWrites.Kind.TRANSCRIBE) { TranscriptRepository.retry(app, displayName, language) }
    }

    /**
     * Everything after the language is settled: the estimate confirmation if it is on (or, with it
     * off, only the long-call line for a long call on the phone), otherwise straight to the queue.
     * [language] is a per-recording pick, null meaning "use the setting".
     */
    val continueTranscription: (String, String?) -> Unit = { displayName, language ->
        val prefs = AppPreferences(context)
        // An import ALWAYS confirms, whatever the setting says. The setting was turned off by
        // someone who had seen the estimate for their own calls, which are minutes long and in the
        // language they speak; an imported file is neither, and may be an hour of a lecture. See
        // startTranscription for the same argument about the language.
        val isImport = ImportedRecording.isImported(displayName)
        // A cloud service (#48) takes seconds and keeps the phone idle, so the "keeps your phone busy"
        // dialog does not apply; sending was agreed to once, when the service was chosen.
        val isCloud = TranscriptionRouting.skipsRunConfirmation(prefs)
        if (isCloud) {
            enqueueTranscription(displayName, language)
        } else {
            // Estimating is arithmetic on a duration read from the container — microseconds — so the
            // dialog can open with the answer already in it rather than spinning first. Read even
            // when the notice is off: a long call still gets the long-call line.
            transcriptScope.launch {
                val audioMs = withContext(Dispatchers.IO) {
                    val uri = libraryRecordings.firstOrNull { it.displayName == displayName }?.uri
                    uri?.let { AudioDecoder.durationMs(context, it) } ?: 0L
                }
                val confirmation = LongTranscriptionWarning.confirmation(
                    isCloud = false,
                    isImport = isImport,
                    confirmBeforeRun = prefs.getTranscriptionConfirmBeforeRun(),
                    audioMs = audioMs,
                )
                if (confirmation == LongTranscriptionWarning.Confirmation.NONE) {
                    enqueueTranscription(displayName, language)
                } else {
                    val estimate = if (audioMs <= 0L) null else TranscriptionEstimate.estimateMs(
                        audioMs = audioMs,
                        cost = TranscriptionRouting.runCost(prefs),
                    )
                    confirmTranscribe = TranscribeRequest(displayName, estimate, language, audioMs)
                }
            }
        }
    }

    /**
     * Starts transcription, or explains why it cannot.
     *
     * The worker retries indefinitely while its model is absent, which is right for a download still
     * in flight but wrong for a tap: nothing would appear to happen, for ever. So the same condition
     * the worker checks is checked here, where it can be said out loud — and it stays ahead of both
     * dialogs, since asking someone to choose a language for work that cannot start would be a worse
     * kind of nothing-happens than the one it already guards against.
     */
    val proceedTranscription: (String) -> Unit = { displayName ->
        val prefs = AppPreferences(context)
        if (ImportedRecording.isImported(displayName) || prefs.getTranscriptionAskLanguage()) {
            // An import ALWAYS asks, whatever the setting says. The setting means "my calls are in
            // the language I set", and it is true — a phone's calls are mostly in one language. An
            // imported file is the one thing in the library that is nobody's call: a voice note from
            // abroad, a lecture, an interview. Transcribing an hour of Hebrew as English produces
            // fluent nonsense and no error, and the whole run has to be done again.
            askLanguageFor = displayName
        } else {
            continueTranscription(displayName, null)
        }
    }

    /** What a Drive-only call is pinned to: its name, Drive URI and size as the list shows them now; null for any other call. */
    val driveOnlyPinnedOf: (String) -> com.baba.callvault.transcription.DriveOnlyTap.Pinned? = { name ->
        libraryRecordings.firstOrNull { it.displayName == name }
            ?.takeIf { it.source == com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource.DRIVE }
            ?.let { com.baba.callvault.transcription.DriveOnlyTap.pinnedOf(it.displayName, it.localUri?.toString(), it.driveUri?.toString(), it.driveSizeBytes) }
    }

    val startTranscription: (String) -> Unit = { displayName ->
        // No length limit: a long call is transcribed like any other.
        if (!TranscriptionRouting.canStart(context)) {
            // A cloud service (#48) never needs the model; only "on this phone" can be missing one.
            showModelMissing = true
        } else {
            // Only in Drive: the tap says what it will download first (G10 §7.5), then goes on exactly as any other tap.
            val pinned = driveOnlyPinnedOf(displayName)
            if (pinned != null) confirmDriveOnly = pinned else proceedTranscription(displayName)
        }
    }

    // Both answers on the import card transcribe, so an import starts one as soon as the list knows
    // about it. startTranscription is the same gate every other entry point uses — model, then the
    // two asks an import always makes — so nothing here is a second implementation.
    LaunchedEffect(transcribeWhenListed, libraryRecordings) {
        val pending = transcribeWhenListed ?: return@LaunchedEffect
        if (libraryRecordings.any { it.displayName == pending }) {
            transcribeWhenListed = null
            startTranscription(pending)
        }
    }

    // Selection mode is its own flag, not "the set is non-empty": the "Deselect all" row clears every
    // pick but keeps the bar up (only the back arrow leaves), so the mode has to outlive an empty set.
    // Kept beside the set and restored with it, so the two cannot fall out of step across a rotation.
    var recordingsSelecting by rememberSaveable { mutableStateOf(false) }
    val selectionMode = recordingsSelecting || selection.isNotEmpty()
    val selectedItems = remember(selection, uiState.recordings) {
        uiState.recordings.filter { it.uri in selection }
    }
    val clearSelection = {
        selection = emptySet()
        recordingsSelecting = false
    }

    // Back leaves selection mode rather than the screen — the standard behaviour, and without it the
    // only way out would be the close button.
    BackHandler(enabled = selectionMode) { clearSelection() }

    // The ON_RESUME refresh lives in AppNavigationScreen, not here. refresh() is not only a list
    // reload: it recomputes the status card, sweeps setup health and silently re-grants
    // WRITE_SECURE_SETTINGS. Hooking that to this screen made the heal conditional on the recordings
    // list being what the user happens to be looking at, which stops being true the moment there is
    // more than one section. Exactly one observer exists, and it is in the shell.

    // Audio started on the list stops when the list goes, as it does when a recording's page is
    // closed — except when the list was left for the playing recording's own page, which takes it on.
    val recordingsListShowing = section == HomeSection.Recordings && playbackFor == null && readingFor == null && clipFor == null
    LaunchedEffect(recordingsListShowing) {
        if (ListPlayback.stopsOnLeavingList(recordingsListShowing, ListPlayback.openTarget(playbackFor, openWhenListed, com.baba.callvault.services.playback.PlaybackSession.playingRecordingName())) &&
            playback.phase != RecordingPlaybackController.Phase.IDLE
        ) viewModel.stopPlayback()
    }

    // A page's own waveform draw stops when the user leaves that page (not on a rotation: the view model holds the names).
    LaunchedEffect(playbackFor, clipFor) { viewModel.pageDrawsShowing(setOfNotNull(playbackFor, clipFor)) }

    // While a track is playing, tick the player position so the slider tracks playback.
    LaunchedEffect(playback.phase) {
        while (playback.phase == RecordingPlaybackController.Phase.PLAYING) {
            viewModel.syncPlaybackPosition()
            delay(500)
        }
    }

    // Hidden, not closed, while "Share a part" opened from it is showing: back from the clip returns to it.
    playbackFor?.takeIf { clipFor == null }?.let { displayName ->
        // The combined list, so a transcribe-only import can still be played, shared and deleted
        // from its own screen while it exists. It is kept out of the LIST, not out of the app.
        val openItem = libraryRecordings.firstOrNull { it.displayName == displayName }
        if (openItem == null) {
            // The recording went away underneath us — a retention sweep, or a delete from elsewhere.
            playbackFor = null
        } else {
            // Leaving stops the audio. A recording that went on playing from a screen the user had
            // already left is how this was noticed — and on a private call, sound continuing after
            // you have visibly closed it is the wrong kind of surprise.
            val closePlayback = {
                viewModel.stopPlayback()
                playbackFor = null
            }
            BackHandler { closePlayback() }

            // Watched, not drawn here. A long call takes minutes to draw, and a draw owned by this
            // page died when the page closed, so it never finished (issue #63). The queued draw
            // outlives the page, and the bars appear the moment it saves them. Keyed by the
            // recording, so opening a different one starts again rather than showing the last.
            val peaks by produceState(FloatArray(0), displayName) {
                value = FloatArray(0)
                var queued = false
                RecordingExtrasRepository.observeWaveform(context, displayName).collect { drawn ->
                    value = drawn
                    if (drawn.isEmpty() && !queued) {
                        queued = true
                        WaveformDrawWorker.enqueuePage(context, displayName, openItem.uri, openItem.sizeBytes, openItem.lastModified)
                    }
                }
            }
            val note by remember(displayName) {
                RecordingExtrasRepository.note(context, displayName)
            }.collectAsStateWithLifecycle(initialValue = "")

            val summaryState by rememberSummaryState(displayName)

            val tags by remember(displayName) {
                TagRepository.tagsFor(context, displayName)
            }.collectAsStateWithLifecycle(initialValue = emptyList())
            val knownTags by remember {
                TagRepository.allTags(context)
            }.collectAsStateWithLifecycle(initialValue = emptyList())
            val isFavourite by remember(displayName) {
                FavouriteRepository.isFavourite(context, displayName)
            }.collectAsStateWithLifecycle(initialValue = false)
            val flags by remember(displayName) {
                FlagRepository.flagsFor(context, displayName)
            }.collectAsStateWithLifecycle(initialValue = emptyList())

            PlaybackScreen(
                item = openItem,
                playback = playback,
                transcriptStatus = transcriptStatuses[displayName] ?: TranscriptStatus.NONE,
                // The same smoothed figure the list row shows, so opening a recording mid-run does
                // not swap a percentage for a bare spinner.
                transcriptPercent = transcribingShown.percentFor(displayName),
                summaryState = summaryState,
                peaks = peaks,
                note = note,
                onNoteChange = HomeUserWrites.noteSaver(context, displayName, openItem),
                flags = flags,
                onPlayFromFlag = { atMs -> viewModel.playFrom(openItem.uri, atMs.toInt()) },
                onRemoveFlag = { atMs ->
                    HomeUserWrites.tagWrite(context, displayName, openItem) { FlagRepository.remove(it, displayName, atMs) }
                },
                isFavourite = isFavourite,
                onToggleFavourite = {
                    if (unstarAsk == null) transcriptScope.launch { UnstarGuard.toggle(context, openItem, isFavourite)?.let { offerUnstarAsk(it) } }
                },
                tags = tags,
                knownTags = knownTags.map { it.tag },
                onAddTag = { text ->
                    HomeUserWrites.tagWrite(context, displayName, openItem) { TagRepository.add(it, displayName, text) }
                },
                onRemoveTag = { tag ->
                    HomeUserWrites.tagWrite(context, displayName, openItem) { TagRepository.remove(it, displayName, tag) }
                },
                onRenameTag = { tag, newName ->
                    HomeUserWrites.tagWrite(context, null, null) { TagRepository.rename(it, tag, newName) }
                },
                onDeleteTagEverywhere = { tag ->
                    HomeUserWrites.tagWrite(context, null, null) { TagRepository.deleteEverywhere(it, tag) }
                },
                onDismissSuggestedTag = { tag ->
                    HomeUserWrites.tagWrite(context, displayName, openItem) { TagRepository.dismissSuggestion(it, displayName, tag) }
                },
                onSummarise = { SummaryScheduler.fromScreen(context, displayName) },
                onStopSummary = { SummaryScheduler.stopFromScreen(context, displayName) },
                onBack = closePlayback,
                onPlay = { viewModel.play(openItem.uri) },
                onPause = { viewModel.pausePlayback() },
                onResume = { viewModel.resumePlayback() },
                onSeek = { viewModel.seekOrStart(openItem.uri, it) },
                onSkip = { viewModel.skipPlayback(it) },
                onCycleSpeed = { viewModel.cyclePlaybackSpeed() },
                onOpenTranscript = {
                    // Over a recording's own screen another call would clash with its player.
                    readingOrder = ArrayList()
                    transcriptFor = displayName
                },
                onTranscribe = { startTranscription(displayName) },
                onShare = { openShare(listOf(displayName), SharePart.RECORDING, displayName) },
                onSharePart = {
                    clipFromMs = if (playback.activeUri == openItem.uri) playback.positionMs.toLong() else 0L
                    clipFor = displayName
                },
                // Confirm first, and ask which copies when there are two of them — the same
                // question the row's menu asks. This used to delete on the spot with nothing to
                // stop it, on the one screen where a mis-tap costs the whole recording.
                onDelete = { confirmDeleteFor = displayName }
            )
        }
    }

    // "Share a part", over the list or over the recording's own page.
    clipFor?.let { displayName ->
        val clipItem = libraryRecordings.firstOrNull { it.displayName == displayName }
        if (clipItem == null) {
            clipFor = null
        } else {
            val closeClip = {
                // Stop a preview only; audio the recording's page was already playing is its own.
                if (playbackFor == null) viewModel.stopPlayback()
                clipFor = null
            }
            BackHandler { closeClip() }
            val clipPeaks by produceState(FloatArray(0), displayName) {
                var queued = false
                RecordingExtrasRepository.observeWaveform(context, displayName).collect { drawn ->
                    value = drawn
                    // Opened from the list, the shape may never have been drawn; queue it as the page does.
                    if (drawn.isEmpty() && !queued) {
                        queued = true
                        WaveformDrawWorker.enqueuePage(context, displayName, clipItem.uri, clipItem.sizeBytes, clipItem.lastModified)
                    }
                }
            }
            val clipFlags by remember(displayName) {
                FlagRepository.flagsFor(context, displayName)
            }.collectAsStateWithLifecycle(initialValue = emptyList())
            ShareClipScreen(
                item = clipItem,
                initialPositionMs = clipFromMs.takeIf { it >= 0 },
                playback = playback,
                peaks = clipPeaks,
                flags = clipFlags,
                transcriptStatus = transcriptStatuses[displayName] ?: TranscriptStatus.NONE,
                onPlayFrom = { viewModel.playFrom(clipItem.uri, it.toInt()) },
                onPause = { viewModel.pausePlayback() },
                onSyncPosition = { viewModel.syncPlaybackPosition() },
                onTranscribeWholeCall = { startTranscription(displayName) },
                onBack = closeClip,
            )
        }
    }

    // The pill beside the title, on whichever section is showing. One slot, two claimants:
    // transcription wins while it is working, because it is transient and explains something
    // happening right now, whereas the support pill is always there and loses nothing by waiting.
    val titleTrailing: @Composable () -> Unit = {
        if (transcribingShown.occupiesTitleSlot) {
            TranscribingPill(state = transcribingShown, onClick = { showTranscribingSheet = true })
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SupportPill(onClick = { showSupport = true })
                // Where the Telegram card goes when the user long-presses it away — moved, not dismissed,
                // because someone who tucks it away has usually joined and may still want the way back.
                // Long-pressing here undoes it, which is the only way back: nothing else mentions it.
                // Main screen only: on the pages it crowded the title row, and with a long title pushed
                // the settings icon off screen (OP9, 2026-10-21).
                if (communityTucked && section == HomeSection.Hub) {
                    Spacer(Modifier.width(8.dp))
                    CommunityPill(
                        onClick = { context.openTelegramGroup() },
                        onLongClick = {
                            preferences.setCommunityTucked(false)
                            communityTucked = false
                            Toast.makeText(context, R.string.home_community_restored_hint, Toast.LENGTH_SHORT).show()
                        },
                    )
                }
            }
        }
    }

    // One section at a time, and none of them while a recording is open over the lot — or while a
    // transcript is being read on a page of its own, which likewise replaces the section rather than
    // sitting over it. Both are drawn below, as the only other full-screen things this shell emits.
    //
    // The switch is here, below every piece of state above it, and that placement is the point: see
    // the function's KDoc. Nothing in a section branch may remember anything it would mind losing.
    // "Share a part" replaces the section too.
    if (playbackFor == null && readingFor == null && clipFor == null) when (section) {

    HomeSection.Hub -> {
        // Re-read on arrival rather than once for the life of the shell. The guard inside
        // LibraryCounts answers "is there a transcripts database?" at the moment it is called, and a
        // flow remembered before the user's first transcription would keep answering zero until the
        // app was restarted. Keyed on the section, so every visit to the hub asks again — and the
        // hub is the only thing that asks at all.
        val transcriptsCount by remember(section) { LibraryCounts.transcribed(context) }
            .collectAsStateWithLifecycle(initialValue = 0)
        val summariesCount by remember(section) { LibraryCounts.summarised(context) }
            .collectAsStateWithLifecycle(initialValue = 0)

        HubScreen(
            modifier = modifier,
            recordingsCount = uiState.recordings.size,
            transcriptsCount = transcriptsCount,
            summariesCount = summariesCount,
            listState = hubGridState,
            isRefreshing = isPullRefreshing,
            onRefresh = { viewModel.pullToRefresh() },
            onOpenSection = onSelectSection,
            onOpenSettings = onOpenSettings,
            onOpenCommunity = { context.openTelegramGroup() },
            onTuckCommunity = {
                preferences.setCommunityTucked(true)
                communityTucked = true
                Toast.makeText(context, R.string.home_community_tucked_hint, Toast.LENGTH_LONG).show()
            },
            communityTucked = communityTucked,
            titleTrailing = titleTrailing,
            // The state of the app, all on the page a notification about it now lands on. Kept off
            // the recordings list rather than drawn in both places: a banner in two places is two
            // places to dismiss it, and the point of the hub is that the list is only the list.
            statusCards = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // When the phone itself refuses the grant (OnePlus/OPPO/realme, Xiaomi), turning Wireless
                    // debugging on cannot restore it — a tester did it twice. Name the phone's own switch instead,
                    // and open Developer options where it lives (backlog #6).
                    // The words say "an update removed it" only when an observation tied to the install saw the grant held before this one and not
                    // held under it (W3-G08 §5.1, #405). Until the off-main read answers, or when it cannot, the sentence is the neutral, true one.
                    val grantCause by produceState<GrantCause?>(null, uiState.status) {
                        value = if (uiState.status != HomeViewModel.HomeStatus.UPDATE_REGRANT_NEEDED) null else withContext(Dispatchers.IO) {
                            GrantObservations.observe(context)
                            val gate = if (ShellGrantGate.shouldAdvise(AdbShell.shellGrantState(context), AdbShell.hasWriteSecureSettings(context))) {
                                AdbShell.oemGate(context)
                            } else {
                                null
                            }
                            GrantCause(gate, GrantObservations.lostByThisUpdate(context))
                        }
                    }
                    val grantBlockedBy = grantCause?.gate
                    val grantBody = GrantObservations.body(grantBlockedBy != null, grantCause?.lostByUpdate)
                    // R5: the same card, amber, when everything is set up but the phone can still stop a call being
                    // recorded. Only ever in place of "Ready"; a real error or a failed call keeps its own card.
                    val heroRisk = com.baba.callvault.system.health.RecordingRiskReasons.forHero(
                        statusIsReady = uiState.status.isReady,
                        healthIsProblem = uiState.setupHealth.isProblem,
                        reasons = uiState.riskReasons,
                    )
                    if (heroRisk.isNotEmpty()) {
                        RiskStatusCard(
                            reasons = heroRisk,
                            unchecked = uiState.riskUnchecked,
                            mode = uiState.privilegedMode,
                            onFix = { com.baba.callvault.system.health.RecordingRiskReasons.launchFix(context, it) },
                            onSetRecordingState = { viewModel.setRecordingState(it) },
                        )
                    } else {
                    HeroStatusCard(
                        status = uiState.status,
                        health = uiState.setupHealth,
                        mode = uiState.privilegedMode,
                        suggestionOverride = when {
                            uiState.status != HomeViewModel.HomeStatus.UPDATE_REGRANT_NEEDED -> null
                            grantBody == GrantObservations.Body.OEM_SWITCH -> grantBlockedBy?.let { stringResource(bodyFor(it)) }
                            grantBody == GrantObservations.Body.NEUTRAL -> stringResource(R.string.home_status_grant_missing_suggestion)
                            else -> null
                        },
                        onAction = when (uiState.status) {
                            HomeViewModel.HomeStatus.UPDATE_REGRANT_NEEDED -> {
                                if (grantBlockedBy != null) { { context.openDeveloperSettings() } } else { { context.openWirelessDebugging() } }
                            }
                            // The same pairing flow as setup: its notification takes the code, and Wireless
                            // debugging's page is where "Pair device with pairing code" lives (issue #43).
                            HomeViewModel.HomeStatus.PAIRING_LOST -> {
                                {
                                    if (com.baba.callvault.integrations.adb.PairAgain.begin(context)) context.openWirelessDebugging()
                                }
                            }
                            HomeViewModel.HomeStatus.NEEDS_WIFI -> onOpenSettings // "Keep recording off Wi-Fi" lives in Settings (BabApps item 115)
                            HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED, HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL -> { { runCatching { com.baba.callvault.services.recording.ReadinessWifiWords.wifiSettingsIntent(context).send() } } } // #554 D1
                            // The switch the user turned off lives on the system's Wireless debugging page (review C97).
                            HomeViewModel.HomeStatus.WD_OFF_BY_USER, HomeViewModel.HomeStatus.WD_OFF_BY_USER_USB_ON, HomeViewModel.HomeStatus.WD_OFF_ASKING -> {
                                { context.openWirelessDebugging() }
                            }
                            // Samsung's Auto Blocker screen, where the user turns it off (BabApps #418).
                            HomeViewModel.HomeStatus.AUTO_BLOCKER, HomeViewModel.HomeStatus.AUTO_BLOCKER_MAYBE -> {
                                { com.baba.callvault.system.AutoBlockerSettings.open(context) }
                            }
                            // The exemption is asked for on the system's own screen (the same intent setup uses).
                            HomeViewModel.HomeStatus.BATTERY_EXEMPTION_NEEDED, HomeViewModel.HomeStatus.BATTERY_EXEMPTION_ADVISED -> {
                                {
                                    // The answer is judged at the next look, so a decline here is never overridden (BabApps #421).
                                    // Committed on IO BEFORE the screen opens, so the resume pass cannot judge first.
                                    listScope.launch {
                                        withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            runCatching { com.baba.callvault.system.battery.BatteryAllowList.markUserAsked(context) }
                                        }
                                        runCatching { context.startActivity(batteryAllowIntent(context)) }
                                            .onFailure {
                                                runCatching { context.startActivity(ForegroundStartGuard.appSettingsIntent(context)) }
                                            }
                                    }
                                }
                            }
                            // The toggle lives in the system's privacy settings (and quick settings), not in CallVault (BabApps #409).
                            HomeViewModel.HomeStatus.MIC_OFF -> {
                                { com.baba.callvault.system.health.MicPrivacy.openPrivacySettings(context) }
                            }
                            // The permission is asked for again in the repair form, which lists what is off and marks Required or Optional (N2-020, N2-132).
                            HomeViewModel.HomeStatus.PHONE_PERMISSION_OFF -> onOpenRepairForm
                            // The recording folder is chosen in Settings (review C98).
                            HomeViewModel.HomeStatus.FOLDER_UNAVAILABLE -> onOpenSettings
                            // G07-B §3.3: each card opens where its fix is; the mode lives in Settings.
                            HomeViewModel.HomeStatus.WIFI_ALLOW_PROMPT -> { { com.baba.callvault.services.recording.ReadinessWifiWords.cardAllow(context) } }; HomeViewModel.HomeStatus.ARMED_NEEDS_ALLOW -> { { context.openWirelessDebugging() } } // #554 S-13
                            HomeViewModel.HomeStatus.NO_DEBUGGING -> { { context.openDeveloperSettings() } }
                            HomeViewModel.HomeStatus.SHIZUKU_NO_BIND, HomeViewModel.HomeStatus.SHIZUKU_KILLED -> onOpenSettings
                            else -> null
                        },
                        onSetRecordingState = { viewModel.setRecordingState(it) },
                    )
                    }
                    // G12-A2 (N2-088): calls the gap sweep could not check against the settings of their time. A soft line, never a failure
                    // card; a tap opens Settings, where the debug report is shared.
                    if (uiState.uncheckedCalls > 0) {
                        Text(
                            text = pluralStringResource(R.plurals.home_unchecked_calls, uiState.uncheckedCalls, uiState.uncheckedCalls),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenSettings).padding(horizontal = 4.dp, vertical = 8.dp),
                        )
                    }
                    // G08-B: an optional permission taken away after setup, amber, only while the status card above is not red (design W3-G08 §3.2).
                    if (heroTone(uiState.status) != CvTone.Error) {
                        uiState.optionalCards.forEach { card ->
                            OptionalPermissionCard(card, onAllow = onOpenRepairForm, onDontAskAgain = { viewModel.dismissOptionalCard(card.item) })
                        }
                    }
                    if (uiState.waitingCalls > 0) {
                        WaitingCallsCard(uiState.waitingCalls, uiState.waitingBytes, onOpenSettings)
                    }
                    // G02-E §5e: cut-off calls whose repair awaits the user. The card reads its own rows off the main thread and hides when empty.
                    UnrepairedCallsCard(refreshKey = uiState.waitingCalls to uiState.waitingBytes)
                    RepairedOriginalsCard(refreshKey = uiState.waitingCalls to uiState.waitingBytes)
                    if (uiState.usbScreenLockRisk) {
                        UsbReliabilityAdvisoryCard(
                            fixing = uiState.usbFixInProgress,
                            blockedByRecording = uiState.usbFixBlockedByRecording,
                            onFix = { viewModel.setUsbChargingOnly() },
                        )
                    }
                    // G07-D (§5.4, §5.5): repeated force-stops and background kills. Item 115's single-stop card below gives way to the
                    // force-stop card inside UserStopNotice.cardStopAt, so the two are never shown for the same stops.
                    ForceStopCard()
                    OemKillCard(); KillCard()
                    if (uiState.stoppedByUserAtMillis != null) {
                        StoppedByUserCard(onDismiss = { viewModel.dismissStoppedByUserCard() })
                    }
                    uiState.updatedToVersion?.let { version ->
                        UpdatedBannerCard(
                            version = version,
                            onDismiss = { viewModel.dismissUpdatedBanner() }
                        )
                    }
                    // Settings from an old phone (a device-to-device move): asked once, applied only on a yes (BabApps #431).
                    TransferCard()
                    // Settings this version could not read, and paused backups and clean-up while a skip list is unreadable (G09-A).
                    UnreadableSettingsCard(recordings = uiState.recordings, onDelete = viewModel::deleteRecording)
                    // A configured folder that cannot be read holds clean-up back for starred calls (BabApps #431 round 4).
                    FolderPausedCard(); HideRecordingsCard() // the one-time "Hide recordings from other apps?" (E1, existing installs)
                    // App calls not recorded on purpose: a switched-off app, or a phone that cannot tell the app (G03-A, #433).
                    SkippedAppCallsCard()
                    // What the recorder's trust checks refused or held back (W3-G13 §17.3).
                    TrustNoticesCard()
                    // The maker's own background steps, only where a probe found the maker's screen (G08-C, #365).
                    MakerStepsCard()
                    uiState.availableUpdateTag?.let { tag ->
                        UpdateBannerCard(
                            tag = tag,
                            isInstalling = uiState.isUpdateInstalling,
                            progressPercent = uiState.updateProgressPercent,
                            waiting = uiState.updateWait,
                            downloaded = uiState.updateDownloaded,
                            onUseMobileData = viewModel::useMobileDataForUpdate,
                            onUpdate = { viewModel.requestUpdateInstall() }
                        )
                    }
                }
            },
        )
    }

    HomeSection.Transcripts -> {
        // One query for the page, re-read on arrival for the same reason the hub's counts are: the
        // guard inside LibraryCounts answers "is there a transcripts database?" when it is called,
        // and a flow remembered before the user's first transcription would answer empty for ever.
        val entries by remember(section) { LibraryCounts.transcripts(context) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
        // The transcribe-only imports go in as well, so one that nothing else is accounting for —
        // a stopped run, a refusal, a process death before the queue heard about it — is listed
        // here rather than existing on disk and in no list at all. See TranscriptsPage.Groups.waiting.
        // The search line's state lives here with the entries it searches, not in the screen: the
        // page is a branch of this composable and its query has to outlive a rotation the same way.
        val search = rememberPageSearch(TranscriptRepository.PageIndex.TRANSCRIPTS, version = entries)
        // The open "Transcribe again" runs (G10 §7.2): their old words stay readable in Ready. Read off the main thread; null
        // (unread, and until the first read answers) keeps them in working only.
        val redoNames by produceState<Set<String>?>(null, entries) {
            value = com.baba.callvault.data.transcripts.TranscriptRedo.names(context, entries)
        }
        val groups = remember(entries, redoNames, uiState.transcribeOnly, search.query, search.excerpts) {
            val all = TranscriptsPage.group(entries, uiState.transcribeOnly.map { it.displayName }, redoNames = redoNames)
            if (search.isActive) all.matching(search.excerpts.keys) else all
        }

        // Files beside recordings that still hold deleted text after 10 minutes (G11-A2 §2.3): said, while CallVault keeps trying.
        val staleSidecars by remember(section) { TextSidecarRefresh.staleCount(context) }
            .collectAsStateWithLifecycle(initialValue = 0)
        TranscriptsScreen(
            sidecarNotice = staleSidecars.takeIf { it > 0 }?.let {
                context.resources.getQuantityString(R.plurals.library_text_sidecars_stale_notice, it, it)
            },
            isRefreshing = isPullRefreshing,
            onRefresh = { viewModel.pullToRefresh() },
            modifier = modifier,
            groups = groups,
            recordings = libraryRecordings,
            transcribing = transcribingShown,
            listState = transcriptsListState,
            onBack = { onSelectSection(HomeSection.Hub) },
            onOpenSettings = onOpenSettings,
            titleTrailing = titleTrailing,
            query = search.query,
            onQueryChange = search.onQueryChange,
            excerpts = search.excerpts,
            labels = libraryLabels,
            onOpenQueue = { showTranscribingSheet = true },
            // A page of its own, not the sheet. Here the transcript is the destination rather than a
            // look at something you are already standing on, and a sheet over a list of transcripts
            // would be a transcript over a list of transcripts.
            onOpen = { displayName ->
                readingOrder = ArrayList(groups.ready.map { it.displayName })
                readingFor = displayName
                readingFromSummary = false
            },
            // The same gate every other entry point uses: without it a retry on a phone whose model
            // has been deleted would fail exactly the silent way the first attempt did.
            onRetry = { displayName -> startTranscription(displayName) },
            onTranscribeAgain = { displayName -> openTranscribeAgain(listOf(displayName)) },
            // The waiting group's card: its audio is still on the phone, and its own screen is where
            // playing, sharing and deleting it live. Setting playbackFor directly rather than
            // changing section — the recording is deliberately not in Recordings to go back to.
            onOpenAudio = { displayName -> playbackFor = displayName },
            onShare = { displayName ->
                openShare(listOf(displayName), LibraryRowActions.Page.Transcripts.sharePart, libraryTitleOf(displayName))
            },
            onSave = { displayName, format, includeNote ->
                transcriptScope.launch {
                    saveLibraryRow(
                        context = context,
                        displayName = displayName,
                        title = libraryTitleOf(displayName),
                        format = format,
                        speakers = librarySpeakerLabels,
                        exportLabels = libraryExportLabels,
                        parts = ExportParts.forTranscriptPage(includeNote),
                    )
                }
            },
            // The TEXT, never the recording — and the same state, dialog and delete the reading
            // view's own "Delete text" raises, so there is one transcript delete in the app rather
            // than a second one that could come to disagree about what it takes.
            onDelete = { displayName -> deleteTranscriptFor = displayName },
            selection = librarySelectionFor(HomeSection.Transcripts, LibraryRowActions.Page.Transcripts, groups.selectableNames()),
            // The same two answers the share card offers, in the same words. One door asking a
            // question the other does not would make the answer look like a property of how the
            // file arrived, when it is a property of what the user wants from it.
            onImport = { transcribeOnly ->
                pendingImportTranscribeOnly = transcribeOnly
                importPicker.launch(arrayOf(IMPORT_MIME_FILTER))
            },
            importing = uiState.isImporting,
        )
    }

    HomeSection.Summaries -> {
        // Two sources, one observer each, both above the list. Re-read on arrival for the reason
        // the hub's counts are: the guard inside LibraryCounts answers "is there a transcripts
        // database?" when it is called, and a flow remembered before the user's first summary would
        // answer empty for ever.
        val names by remember(section) { LibraryCounts.summarisedNames(context) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
        // The queue, for the whole page at once. rememberSummaryState is per-recording: asked on a
        // row it would put one WorkManager observer and two database observers behind every visible
        // line of the list.
        val workManager = remember(context) { WorkManager.getInstance(context) }
        val workInfos by remember(workManager) {
            com.baba.callvault.ui.common.summaryWorkInfos(workManager)
        }.collectAsStateWithLifecycle(initialValue = emptyList())
        val search = rememberPageSearch(TranscriptRepository.PageIndex.SUMMARIES, version = names)
        val groups = remember(names, workInfos, search.query, search.excerpts) {
            val all = SummariesPage.group(names, SummariesPage.jobsOf(workInfos))
            if (search.isActive) all.matching(search.excerpts.keys) else all
        }

        SummariesScreen(
            isRefreshing = isPullRefreshing,
            onRefresh = { viewModel.pullToRefresh() },
            modifier = modifier,
            groups = groups,
            recordings = libraryRecordings,
            listState = summariesListState,
            onBack = { onSelectSection(HomeSection.Hub) },
            onOpenSettings = onOpenSettings,
            titleTrailing = titleTrailing,
            query = search.query,
            onQueryChange = search.onQueryChange,
            excerpts = search.excerpts,
            labels = libraryLabels,
            // The reading view, not the recording's own screen, for three reasons that all point
            // the same way. It already carries the summary at the top, above the words it was
            // written from — which is what anyone checks when a summary looks wrong. It is the same
            // destination a Transcripts row opens, so one rule covers every library row. And it is
            // the only one of the two that can open a row whose recording is gone: the playback
            // screen finds no catalog row and closes itself again, so a tap on an orphan would be
            // swallowed in silence — on a page that exists to keep orphans listed.
            //
            // Leaving it stops the audio, which the page frame already does for Transcripts (#27).
            onOpen = { displayName ->
                readingOrder = ArrayList(groups.ready)
                readingFor = displayName
                readingFromSummary = true
            },
            onShare = { displayName ->
                openShare(listOf(displayName), LibraryRowActions.Page.Summaries.sharePart, libraryTitleOf(displayName))
            },
            onSave = { displayName, format ->
                transcriptScope.launch {
                    saveLibraryRow(
                        context = context,
                        displayName = displayName,
                        title = libraryTitleOf(displayName),
                        format = format,
                        speakers = librarySpeakerLabels,
                        exportLabels = libraryExportLabels,
                        // The summary alone, never the transcript, the note or the tags (N2-085).
                        parts = ExportParts.SUMMARY_ONLY,
                    )
                }
            },
            // The summary alone. Never TranscriptCascade, which would take the transcript, the note
            // and the tags with it — the text the summary was written FROM, thrown away because
            // somebody disliked the write-up of it.
            onDelete = { displayName -> deleteSummaryFor = displayName },
            selection = librarySelectionFor(HomeSection.Summaries, LibraryRowActions.Page.Summaries, groups.selectableNames()),
            // No confirmation, like the card's own Stop: stopping is the safe direction, and the
            // abort has to come first because cancelling the worker does not interrupt a generate.
            onStop = { SummaryScheduler.stopAllFromScreen(context) },
        )
    }

    HomeSection.Recordings -> CvScaffold(
        modifier = modifier.fillMaxSize(),
        // Named for the section, not the app. The app's name belongs on the hub, which is what a
        // back arrow here now leads to — a section titled "CallVault" with an arrow back to
        // CallVault says nothing about where either of them goes.
        title =
            if (selectionMode) pluralStringResource(R.plurals.home_selected_count, selection.size, selection.size)
            else stringResource(R.string.home_recordings_title),
        // Leaving selection mode comes first: while rows are selected the arrow has to undo that,
        // not the navigation, or the only way out of selection would be the close button.
        onBack = if (selectionMode) clearSelection else ({ onSelectSection(HomeSection.Hub) }),
        // Nothing beside the title while selecting: the title is a count of what is selected, and a
        // pill next to it would read as part of it.
        titleTrailing = if (selectionMode) null else titleTrailing,
        actions = {
            if (selectionMode) {
                // Select-all is NOT here any more: it is a "Select all" row at the top of the list
                // (below). The bar carries only the two things done TO a selection, and both go inert
                // at zero picked — the mode can now be open with nothing selected.
                val hasPicked = selection.isNotEmpty()
                val recordingsTitle = stringResource(R.string.home_recordings_title)
                IconButton(
                    enabled = hasPicked,
                    onClick = {
                        val shared = selectedItems
                        openShareKeeping(shared.map { it.displayName }, SharePart.RECORDING, recordingsTitle) { rest ->
                            selection = shared.filter { it.displayName in rest }.map { it.uri }.toSet()
                        }
                        clearSelection()
                    },
                ) {
                    Icon(
                        imageVector = Icons.Filled.Share,
                        contentDescription = stringResource(R.string.home_share),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(enabled = hasPicked, onClick = { showBulkDelete = true }) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.home_delete),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = stringResource(R.string.home_open_settings),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                RecordingsOverflowMenu(onOpenTrash = onOpenTrash)
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
        // One recording row, shared by the recordings list and "All calls" (which adds how it was recorded).
        val recordingRow: @Composable (RecordingItem, String?) -> Unit = { item, originLabel ->
            RecordingRow(
                originLabel = originLabel,
                searchReason = listing.reasons[item.displayName],
                item = item,
                playback = playback,
                deleting = item.uri in uiState.deletingUris,
                selectionMode = selectionMode,
                selected = item.uri in selection,
                onToggleSelected = {
                    // Long-press enters selection mode; while in it, a tap toggles. Setting
                    // the flag here means un-picking down to zero no longer drops out of the
                    // mode — only the back arrow / clearSelection does.
                    recordingsSelecting = true
                    selection = if (item.uri in selection) selection - item.uri
                                else selection + item.uri
                },
                // Plays in place, on the list: asked for so a run of calls can be listened
                // through without opening each one. Skipping and speed stay on the page.
                onShare = { openShare(listOf(item.displayName), SharePart.RECORDING, libraryTitleOf(item.displayName)) },
                onPlayUri = { uri -> viewModel.play(uri) },
                // Opens the recording. Deliberately does NOT start it: a tap meant to look
                // at a call would begin playing it out loud, which on a recording of a
                // private conversation is the wrong default in a room with other people.
                // If THIS row is already playing, the page carries on from the same spot;
                // if another row is, that one stops, since nothing on screen would own it.
                onOpenPlayback = {
                    val active = playback.activeUri
                    val isActive = active != null &&
                        active in listOfNotNull(item.uri, item.localUri, item.driveUri)
                    if (active != null && ListPlayback.stopsOnOpening(isActive)) viewModel.stopPlayback()
                    playbackFor = item.displayName
                },
                onPause = { viewModel.pausePlayback() },
                onResume = { viewModel.resumePlayback() },
                onSeek = { viewModel.seekTo(it) },
                onDeleteAll = { viewModel.deleteRecording(item) },
                onTrash = { viewModel.deleteRecording(item, com.baba.callvault.data.trash.DeleteChoice.TRASH) },
                onDeleteUri = { uri -> viewModel.deleteUri(uri) },
                onDeletePinned = { viewModel.deletePinnedCopy(item, it) },
                transcriptStatus = transcriptStatuses[item.displayName] ?: TranscriptStatus.NONE,
                // Only the recording actually in hand gets the number; every other row that
                // happens to be queued keeps spinning, because none of them has started.
                transcriptPercent = transcribingShown.percentFor(item.displayName),
                onTranscribe = { startTranscription(item.displayName) },
                onOpenTranscript = {
                    // Only calls with a finished transcript, in the list's own sort and filters.
                    readingOrder = ArrayList(
                        listedNames.filter { transcriptStatuses[it] == TranscriptStatus.DONE }
                    )
                    transcriptFor = item.displayName
                },
                // Retry runs through the same gate: without a model it would fail exactly the
                // same silent way a first attempt does.
                onRetryTranscript = { startTranscription(item.displayName) },
                onMerge = { mergeFor = item },
                isFavourite = item.displayName in uiState.favourites,
                onToggleFavourite = {
                    val starred = item.displayName in uiState.favourites
                    if (unstarAsk == null) transcriptScope.launch { UnstarGuard.toggle(context, item, starred)?.let { offerUnstarAsk(it) } }
                },
                onSharePart = {
                    clipFromMs = -1L
                    clipFor = item.displayName
                },
                // Only offered on a recording that actually came from a merge; there is
                // nothing to take apart otherwise.
                mergedPartCount = mergedCounts[item.displayName] ?: 0,
                onUnMerge = if (item.displayName in mergedCounts) {
                    {
                        mergeScope.launch {
                            unMergeLabels = viewModel.mergedPartLabels(item.displayName)
                            unMergeFor = item
                        }
                    }
                } else null
            )
        }

        // Swipe sideways anywhere on the page to change between "Recordings" and "All calls", in step
        // with the switch. A child that scrolls sideways (the chip row) consumes its own drags first,
        // and the rows have no swipe actions of their own, so nothing else competes for the gesture.
        val swipeLayoutRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val swipeThresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 72.dp.toPx() }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(uiState.callsView, selectionMode, swipeLayoutRtl) {
                    if (selectionMode) return@pointerInput
                    var total = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { total = 0f },
                        onDragEnd = {
                            CallsViewSwipe.target(uiState.callsView, total, swipeThresholdPx, swipeLayoutRtl)
                                ?.let { viewModel.setCallsView(it) }
                        },
                        onDragCancel = { total = 0f },
                    ) { _, dragAmount -> total += dragAmount }
                }
        ) {
        // Pinned above the list, so typing a name never scrolls out of reach: the search line, then
        // the "Recordings | All calls" switch (option D, 2026-11-03). The same page shows either the
        // recordings or every call in the phone's call log, lined up with the recordings made of them.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 20.dp, end = 20.dp,
                    top = innerPadding.calculateTopPadding() + 8.dp, bottom = 8.dp
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SearchLine(
                query = uiState.contactQuery,
                onQueryChange = { viewModel.setContactQuery(it) },
                placeholder = stringResource(R.string.home_search_contacts_hint),
                suggestions = listing.suggestions,
            )
            CallsViewSwitch(callsView = uiState.callsView, onChange = { viewModel.setCallsView(it) })
        }
        CvPullToRefresh(
            isRefreshing = isPullRefreshing,
            onRefresh = { viewModel.pullToRefresh() },
            topPadding = 0.dp,
            modifier = Modifier.weight(1f),
        ) {
            LazyColumn(
                state = if (uiState.callsView) callsListState else listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 20.dp,
                    end = 20.dp,
                    top = 0.dp,
                    bottom = innerPadding.calculateBottomPadding() + 28.dp
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // The status card and the update banners are on the hub, not here. They are about the
                // app rather than about this list, the notifications that raise them now route to the
                // hub, and drawing them in both places would make each of them two things to dismiss.

                val recordings = listing.rows

                if (uiState.callsView) {
                    item { CallFilterChips(selected = uiState.callFilter, onSelect = { viewModel.setCallFilter(it) }) }
                    val entries = listing.callHistory.orEmpty()
                    if (entries.isEmpty()) {
                        if (uiState.callsLoaded) item { EmptyCalls(hasPermission = PermissionChecks.hasCallLogPermission(context)) }
                    } else {
                        itemsIndexed(entries, key = { i, e ->
                            when (e) {
                                is CallHistory.Entry.Recorded<*> -> "rec-" + (e.recording as RecordingItem).uri
                                is CallHistory.Entry.NotRecorded -> "call-${e.call.startedAt}-$i"
                            }
                        }) { _, entry ->
                            when (entry) {
                                is CallHistory.Entry.Recorded<*> -> (entry.recording as RecordingItem).let { rec ->
                                    recordingRow(rec, originLabelOf(rec))
                                }
                                is CallHistory.Entry.NotRecorded ->
                                    CallHistoryRow(entry.call, uiState.callSimLabels[entry.call.startedAt])
                            }
                        }
                    }
                } else {

                // The search line is pinned above the list (see the header). Typing narrows by contact;
                // the chips below narrow by everything else.

                // The count alone. The section header that used to sit beside it said "RECORDINGS"
                // under a bar that now says the same thing, because this is a section with its own
                // title rather than one block on a single Home screen.
                if (recordings.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.home_recordings_count, recordings.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 2.dp)
                        )
                    }
                }

                // Faceted filter chips on ONE row that scrolls sideways, shown once there is anything to filter.
                if (uiState.recordings.isNotEmpty()) {
                    item {
                        RecordingFilterBar(
                            sourceFilter = uiState.sourceFilter,
                            directionFilter = uiState.directionFilter,
                            dateFilter = uiState.dateFilter,
                            availableDates = listing.dates,
                            tagFilter = uiState.tagFilter,
                            availableTags = listing.tags,
                            appFilter = uiState.appFilter,
                            appOptions = listing.appFilters,
                            onAppFilterChange = { viewModel.setAppFilter(it) },
                            onTagFilterChange = { viewModel.setTagFilter(it) },
                            favouritesOnly = uiState.favouritesOnly,
                            hasFavourites = uiState.favourites.isNotEmpty(),
                            onFavouritesOnlyChange = { viewModel.setFavouritesOnly(it) },
                            onSourceFilterChange = { viewModel.setSourceFilter(it) },
                            onDirectionFilterChange = { viewModel.setDirectionFilter(it) },
                            onDateFilterChange = { viewModel.setDateFilter(it) },
                            sortOrder = uiState.sortOrder,
                            onSortChange = { viewModel.setSortOrder(it) },
                        )
                    }
                }

                if (recordings.isEmpty()) {
                    // Only once the list has actually been read. Before that the list is *unknown*, and
                    // announcing "no recordings yet" to someone with sixty of them — for the half second
                    // it takes to read the folder — is simply wrong.
                    if (listing.basis == HomeListing.Basis.Loaded) item {
                        when (listing.emptyState) {
                            RecordingsEmptyState.FINDING -> FindingRecordingsCard()
                            RecordingsEmptyState.NO_SEARCH_MATCH -> NoMatchesCard(
                                title = stringResource(R.string.home_search_empty_title, uiState.contactQuery.trim()),
                                hint = stringResource(R.string.home_search_empty_hint),
                                actionLabel = stringResource(R.string.home_search_clear),
                                onAction = { viewModel.setContactQuery("") },
                            )
                            RecordingsEmptyState.NO_FILTER_MATCH -> NoMatchesCard(
                                title = stringResource(R.string.home_filters_empty_title),
                                hint = null,
                                actionLabel = stringResource(R.string.home_filters_clear),
                                onAction = { viewModel.clearFilters() },
                            )
                            else -> EmptyRecordings()
                        }
                    }
                } else {
                    // The "Select all" row, pinned above the rows while selecting (hidden otherwise), so
                    // it sits over the ticks it drives and below the filter bar — "all" means the
                    // currently FILTERED recordings, never every recording behind a filter.
                    if (selectionMode) {
                        item {
                            val allVisibleUris = remember(recordings) { recordings.map { it.uri }.toSet() }
                            val allSel = allVisibleUris.isNotEmpty() && selection.containsAll(allVisibleUris)
                            LibrarySelectAllRow(
                                allSelected = allSel,
                                someSelected = selection.isNotEmpty() && !allSel,
                                selectedCount = selection.size,
                                onClick = { selection = if (allSel) emptySet() else allVisibleUris },
                            )
                        }
                    }
                    items(recordings, key = { it.uri.toString() }) { item -> recordingRow(item, null) }
                }
                } // end of the recordings view
            }

        // Back to the top from anywhere, without flinging. Appears only once scrolling has actually
        // buried the top of the list, so a short library never carries a control it does not need.
        androidx.compose.animation.AnimatedVisibility(
            visible = (if (uiState.callsView) callsListState else listState).firstVisibleItemIndex > 3,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp)
        ) {
            FilledTonalButton(
                onClick = {
                    listScope.launch { (if (uiState.callsView) callsListState else listState).animateScrollToItem(0) }
                },
                // Stated, not defaulted. FilledTonalButton takes secondaryContainer, which in this
                // scheme is CoralDeep — so the default renders a red button in a teal app. The same
                // trap has been hit here before; see the M3-defaults note.
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowUp,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.home_scroll_to_top))
            }
        }
        } // end of the pull-to-refresh box
        } // end of the swipeable page column
        }
    }

    } // end of the section switch

    // Sheets and dialogs any section can raise, and the playback screen with them.
    //
    // Kept OUT of every scaffold. A scaffold is not composed while a recording is open, so a
    // confirmation raised from the playback screen was queued and only appeared once the user went
    // back to the list — which is exactly how it was found. Sections make the same mistake available
    // three more ways: a sheet left inside the recordings scaffold would vanish the moment the user
    // reached the hub, and reappear on the way back.
    if (showTranscribingSheet) {
        TranscribingSheet(
            state = transcribing,
            recordings = libraryRecordings,
            onDismiss = { showTranscribingSheet = false },
            onStopped = { showTranscribingSheet = false }
        )
    }

    if (showBulkDelete) {
        // #539: the trash first. "Move to trash" takes every picked call whole; "Delete permanently" goes on to today's dialog
        // only when it has the which-copies question, and otherwise deletes as today's "Both copies" did.
        val picked = selectedItems
        TrashAwareDelete(
            title = pluralStringResource(R.plurals.home_bulk_delete_title, picked.size, picked.size),
            message = "",
            count = picked.size,
            onTrash = {
                showBulkDelete = false
                viewModel.deleteRecordings(picked, com.baba.callvault.data.trash.DeleteChoice.TRASH)
                clearSelection()
            },
            onPermanent = {
                if (RecordingSelection.needsScopeChoice(picked)) {
                    false
                } else {
                    showBulkDelete = false
                    viewModel.deleteRecordings(picked)
                    clearSelection()
                    true
                }
            },
            permanentDialog = { dismiss, confirmed -> BulkDeleteDialog(
            items = selectedItems,
            needsScopeChoice = RecordingSelection.needsScopeChoice(selectedItems),
            onConfirm = { scope ->
                confirmed()
                showBulkDelete = false
                // "Both copies" (the default, and the only scope when nothing is held in two places)
                // deletes by NAME across both folders — as thorough as a single-row delete, so a row
                // whose stored URI no longer resolves is removed rather than stranded. A narrowed
                // Device-only / Drive-only delete still goes per-URI, which is what that choice means.
                if (scope == DeleteScope.BOTH) {
                    viewModel.deleteRecordings(selectedItems)
                } else {
                    viewModel.deleteUris(RecordingSelection.urisToDelete(selectedItems, scope))
                }
                clearSelection()
            },
            onDismiss = dismiss,
        ) },
            onDismiss = { showBulkDelete = false },
        )
    }
    if (showSupport) {
        SupportDialog(onDismiss = { showSupport = false })
    }
    // The appeal follows the release note rather than replacing it: the note is the reason the
    // user has the app open, and asking mid-note would bury what changed.
    if (showSupportAppeal) {
        SupportDialog(onDismiss = { showSupportAppeal = false })
    }
    if (uiState.showWhatsNew) {
        // Persist the version so the note never reappears for this build, and clear the small
        // "updated" banner too.
        val dismiss = {
            viewModel.markWhatsNewSeen()
            viewModel.dismissUpdatedBanner()
            showSupportAppeal = true
        }
        WhatsNewDialog(onDismiss = dismiss, onOpenSettings = { dismiss(); onOpenSettings() })
    }

    mergeFor?.let { primary ->
        MergeCallsDialog(
            primary = primary,
            candidates = viewModel.mergeCandidates(primary),
            keepOriginals = AppPreferences(context).isKeepOriginalsAfterMerge(),
            progress = mergeProgress,
            onConfirm = { picked ->
                val total = picked.size + 1
                val candidates = viewModel.mergeCandidates(primary)
                val seconds = (primary.durationSeconds ?: 0L) + picked.sumOf { name ->
                    candidates.firstOrNull { it.displayName == name }?.durationSeconds ?: 0L
                }
                // The card stays open and its contents change. Closing it and opening a second
                // dialog meant one surface disappearing and another arriving over it, which flashed.
                mergeProgress = MergeProgressState(
                    isUnMerge = false,
                    current = 1,
                    total = total,
                    detail = mergeDetail(context, total, seconds),
                )
                viewModel.merge(
                    primary.displayName,
                    picked,
                    onPartProgress = { index ->
                        mergeProgress = mergeProgress?.copy(current = (index + 1).coerceAtMost(total))
                    },
                    onPhase = { phase ->
                        // Download / clean-up swap the ring for a spinner + their own label; MERGING
                        // returns it to the n/total count. COMPLETED is left to onDone (finished=true).
                        mergeProgress = mergeProgress?.copy(phase = phase)
                    },
                ) { problem ->
                    // A refusal or failure is the user's to act on — different codecs, or a Drive
                    // download that could not complete — so it is said out loud, not swallowed.
                    if (problem != null) {
                        mergeProgress = null
                        mergeFor = null
                        // G09-A F2: a merge held by the pause opens the card's dialog; the toast is for when nobody could show it.
                        val shownAsDialog = problem == MergeFailure.FROZEN && FreezeTapRequests.offer(FrozenConsumer.MERGE)
                        if (!shownAsDialog) Toast.makeText(context, resources.getString(problem.messageRes()), Toast.LENGTH_LONG).show()
                    } else {
                        mergeProgress = mergeProgress?.copy(current = total, finished = true)
                    }
                }
            },
            onDismiss = { mergeFor = null },
            onCloseProgress = {
                mergeProgress = null
                mergeFor = null
            }
        )
    }

    unMergeFor?.let { merged ->
        UnMergeDialog(
            partLabels = unMergeLabels,
            progress = mergeProgress,
            onConfirm = {
                val total = unMergeLabels.size
                mergeProgress = MergeProgressState(
                    isUnMerge = true,
                    current = 1,
                    total = total,
                    detail = context.resources.getQuantityString(R.plurals.merge_row_badge, total, total),
                )
                viewModel.unMerge(
                    merged.displayName,
                    onPartProgress = { index, _ ->
                        mergeProgress = mergeProgress?.copy(current = (index + 1).coerceAtMost(total))
                    }
                ) { problem ->
                    if (problem != null) {
                        mergeProgress = null
                        unMergeFor = null
                        Toast.makeText(context, resources.getString(problem.messageRes()), Toast.LENGTH_LONG).show()
                    } else {
                        mergeProgress = mergeProgress?.copy(current = total, finished = true)
                    }
                }
            },
            onDismiss = { unMergeFor = null },
            onCloseProgress = {
                mergeProgress = null
                unMergeFor = null
            }
        )
    }

    // The transcript, in whichever frame it was opened in. ONE block of plumbing for both: the data
    // a transcript needs — the text, the summary, the note, the tags, the speaker mapping, the
    // export labels — is the same wherever it is drawn, and a second copy of it for the reading view
    // would be the place the two silently stopped agreeing.
    //
    // A sheet when the recordings list or a recording's own screen raised it; a page when the
    // Transcripts section did. Never both, so the frame is derived rather than stored twice.
    //
    // Outside every scaffold, for the reason given above.
    val readingPresentation = readingFor != null && playbackFor == null
    val openTranscriptFor = if (readingPresentation) readingFor else transcriptFor
    openTranscriptFor?.let { displayName ->
        // Unread until the query answers, so the page can tell "still loading" from "there is none"
        // — the second is reachable now that a summary's row opens this, and deleting the text
        // leaves the summary behind.
        val read by remember(displayName) {
            TranscriptRepository.transcript(context, displayName)
        }.collectAsStateWithLifecycle(initialValue = TranscriptRepository.TranscriptRead.Unread)
        val transcript = (read as? TranscriptRepository.TranscriptRead.Read)?.transcript

        val row = libraryRecordings.firstOrNull { it.displayName == displayName }

        // Explicitly row != null: activeUri is null when nothing is loaded, so comparing it against
        // a null row?.uri would call an idle player "this recording".
        val isThisTrack = row != null && playback.activeUri == row.uri

        val noteSavesFailed by com.baba.callvault.data.UserWrites.failedNotes.collectAsStateWithLifecycle()
        val sheetSummary by rememberSummaryState(displayName)
        // forName, not the raw name: this page is the ordinary destination for a transcript whose
        // recording is gone — every finished transcribe-only import is one — and without it the
        // heading read "20260916_163951.431+0300_import_transcribeonly_PTT-20260916-WA0007.opus"
        // across three lines, where the row that opened it said "PTT-20260916-WA0007".
        val title = RecordingLabel.of(row) ?: RecordingLabel.forName(displayName)

        // #27: a second header line that names WHICH call this is — the number (only when the title
        // is a resolved CONTACT name, so the number is useful extra info rather than a repeat of the
        // title) and the date/time. Gated on contactName, not a string compare against the title: the
        // title is bidi-isolated, so "number != title" would never match and would print it twice.
        // Null for an import or a transcript whose catalog row is gone, so the header stays the title.
        val headerSubtitle = row?.let { r ->
            listOfNotNull(
                r.number?.takeIf { it.isNotBlank() && r.contactName != null },
                com.baba.callvault.ui.common.RecordingWhen.label(context, r),
            ).joinToString(" · ").ifBlank { null }
        }

        // Re-read whenever a transcript is opened rather than held for the life of the screen: the
        // mapping is learned in the background from calls that happen while the app is running, and
        // it can be un-learned by deleting the calls that taught it.
        // Bumped by a swap so the names redraw without waiting for the sheet to be reopened.
        var speakerMapNonce by remember(displayName) { mutableIntStateOf(0) }
        // Per call family (#320): an app call's own layout, never the carrier map; a Swap acts on this family only.
        val speakerFamily by produceState<CallFamily.Family?>(null, displayName) {
            value = CallFamily.of(context, displayName)
        }
        // Resolved once per open (then cached per name): neutral sides until it is known, never a second listing.
        val channelMap by produceState(ChannelMap.UNKNOWN, displayName, speakerMapNonce, speakerFamily) {
            value = speakerFamily?.let { SpeakerTurnsRepository.mapFor(context, displayName, it) } ?: ChannelMap.UNKNOWN
        }
        // Per family too (review G10-D r1): confirming an app call's sides says nothing about carrier calls.
        val speakersConfirmed = remember(speakerMapNonce, speakerFamily) {
            AppPreferences(context).getSpeakerMapConfirmed(app = speakerFamily == CallFamily.Family.APP)
        }

        // The note and the tags travel with an export. Read here rather than inside the sheet so
        // the sheet stays a pure rendering of what it is handed, like everything else it shows.
        val sheetNote by remember(displayName) {
            RecordingExtrasRepository.note(context, displayName)
        }.collectAsStateWithLifecycle(initialValue = "")
        val sheetTags by remember(displayName) {
            TagRepository.tagsFor(context, displayName)
        }.collectAsStateWithLifecycle(initialValue = emptyList())

        // Resolved here because onExport runs from a click, outside composition, where
        // stringResource cannot be called. Without this the Markdown export writes its headings in
        // English while the screen behind it shows them translated.
        val exportLabels = rememberExportLabels()

        // Previous / Next (#27): named the way the list names them, dated the way the header is.
        val neighbours = remember(readingOrder, displayName, libraryRecordings) {
            val (before, after) = TranscriptNeighbours.around(readingOrder, displayName)
            fun describe(name: String?): TranscriptNeighbour? = name?.let { n ->
                val r = libraryRecordings.firstOrNull { it.displayName == n }
                TranscriptNeighbour(n, RecordingLabel.of(r) ?: RecordingLabel.forName(n), r?.let { com.baba.callvault.ui.common.RecordingWhen.label(context, it) })
            }
            describe(before) to describe(after)
        }
        var followPlayback by remember { mutableStateOf(AppPreferences(context).isTranscriptFollowPlayback()) }

        /**
         * Leaving the transcript.
         *
         * The page stops the audio; the sheet does not, and that difference is the whole reason the
         * two frames are told apart. Dismissing the sheet puts the user back on the recordings list,
         * where the playing row is tinted and its own screen is one tap away — something on screen
         * still owns the sound. Leaving the page puts them on a list of transcripts that says nothing
         * about playback at all, so a recording left running there would be playing a private
         * conversation out loud with nothing anywhere to stop it. That is issue #27's complaint, and
         * it is the same rule the playback screen's own back arrow follows.
         */
        val closeTranscript = {
            if (readingPresentation) {
                viewModel.stopPlayback()
                readingFor = null
            } else {
                transcriptFor = null
            }
        }

        // Back leaves the page, exactly as the arrow does. Registered here rather than in the router,
        // so it outranks the router's "back returns to the hub": Compose hands back to the most
        // recently composed enabled handler, and this is composed below that one.
        BackHandler(enabled = readingPresentation) { closeTranscript() }

        TranscriptView(
            transcript = transcript,
            isTranscriptSettled = read is TranscriptRepository.TranscriptRead.Read,
            title = title,
            subtitle = headerSubtitle,
            presentation = if (readingPresentation) TranscriptPresentation.Screen
                           else TranscriptPresentation.Sheet,
            summaryFirst = readingPresentation && readingFromSummary,
            modifier = modifier,
            note = sheetNote,
            // The same table, the same key and the same export the playback screen writes to — a
            // second door onto one note, not a second note. It is the ONLY door for a transcript
            // whose recording is gone, which has no playback screen to reach.
            onNoteChange = HomeUserWrites.noteSaver(context, displayName, row),
            noteSaveFailed = displayName in noteSavesFailed,
            tags = sheetTags,
            positionMs = if (isThisTrack) playback.positionMs.toLong() else -1L,
            // Before play the sheet showed 0:00 / 0:00 for EVERY recording, a healthy 12 s import included
            // (BabApps item 139): the player's own length only exists once the track is loaded. Until
            // then the library's stored length, then where the last transcribed line ends, stand in.
            durationMs = if (isThisTrack && playback.durationMs > 0) playback.durationMs.toLong()
                else row?.durationSeconds?.let { it * 1000L }?.takeIf { it > 0L }
                    ?: transcript?.segments?.maxOfOrNull { it.endMs }
                    ?: 0L,
            isPlaying = isThisTrack && playback.phase == RecordingPlaybackController.Phase.PLAYING,
            isLoading = isThisTrack && playback.phase == RecordingPlaybackController.Phase.LOADING, blockedByCall = isThisTrack && playback.blockedByCall,
            // The catalog row IS the answer, and it is already looked up above for the Uri. A
            // transcript outliving its recording is ordinary — every finished "Transcribe only"
            // import is one — and until this the page drew it the full transport anyway: play, skip,
            // a position that never moved, and lines that invited a tap and answered nothing.
            hasAudio = row != null,
            onDismiss = closeTranscript,
            // playFrom, not seekTo: seekTo only works on a track already prepared, so tapping a
            // line in a recording that is not playing used to do nothing at all.
            onSeekTo = { startMs ->
                row?.uri?.let { viewModel.playFrom(it, startMs.toInt()) }
            },
            onPlay = { row?.uri?.let { viewModel.play(it) } },
            onPause = { viewModel.pausePlayback() },
            onResume = { viewModel.resumePlayback() },
            onSeek = { ms -> row?.uri?.let { viewModel.seekOrStart(it, ms) } },
            onSkip = { viewModel.skipPlayback(it) },
            onCopy = { text -> context.copyToClipboard(displayName, text) },
            onShare = { _ -> openShare(listOf(displayName), SharePart.TRANSCRIPT, libraryTitleOf(displayName)) },
            onExport = { format, document ->
                // The write is off the main thread (G11-C, N2-106 L12): it is the same file the Share sheet writes, and the tap waits on a chooser.
                transcriptScope.launch {
                    val file = withContext(Dispatchers.IO) {
                        TranscriptExportFile.write(
                            context = context,
                            fileName = TranscriptExport.fileName(format, displayName),
                            content = TranscriptExport.render(format, document, exportLabels)
                        )
                    }
                    // A failed write is reported rather than passed over: the user tapped a format and
                    // is waiting for a chooser, so silence would read as the tap not registering and
                    // invite them to try again into the same full cache.
                    if (file == null) {
                        Toast.makeText(
                            context,
                            R.string.transcript_export_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        context.shareTranscriptFile(file, format.mimeType)
                    }
                }
            },
            onDelete = {
                // The SHEET is closed first: an AlertDialog raised over a ModalBottomSheet leaves
                // the user looking at the very text they asked to destroy. Cancelling puts it back —
                // losing the transcript you were reading because you thought better of deleting it
                // is a punishment for changing your mind (mirror176, #27).
                //
                // The PAGE stays put, because a dialog over a screen is ordinary and does not cover
                // what it is asking about. Nothing to restore on cancel, and nothing flashes away
                // and back for someone who only wanted to think about it.
                if (!readingPresentation) {
                    transcriptFor = null
                    reopenTranscriptAfterDelete = displayName
                }
                deleteTranscriptFor = displayName
            },
            // The contact's name is the one already in the header, so a labelled line reads as
            // part of the same conversation rather than introducing a second way to say who called.
            speakerNames = SpeakerNames(
                map = channelMap,
                you = stringResource(R.string.transcript_speaker_you),
                contact = title,
                sideA = stringResource(R.string.transcript_speaker_a),
                sideB = stringResource(R.string.transcript_speaker_b),
                // Unsettled until the user says otherwise — including when nothing has been
                // worked out, which is when being asked is worth the most: the convention needs two
                // agreeing calls, and until then this is the only way to get names at all.
                isGuess = !speakersConfirmed
            ),
            onChooseSpeakerMap = { chosen ->
                transcriptScope.launch {
                    // The family of the transcript on screen (#320), resolved here rather than read from the screen's state,
                    // so a Swap tapped before it resolved still writes the right family (review G10-D r1, kotlin L5). The old
                    // key is the carrier family's. An unknown family shows neutral sides, and a Swap of those stores nothing.
                    val family = CallFamily.of(context, displayName)
                    if (family == CallFamily.Family.UNKNOWN) return@launch
                    val prefs = AppPreferences(context)
                    val app = family == CallFamily.Family.APP
                    if (app) prefs.setSpeakerMapOverrideApp(chosen.key) else prefs.setSpeakerMapOverride(chosen.key)
                    prefs.setSpeakerMapConfirmed(true, app = app)
                    speakerMapNonce++
                }
            },
            onConfirmSpeakers = {
                // Confirming stores no mapping: agreeing with what was worked out leaves it free to
                // improve as more calls are recorded, where pinning it would freeze today's guess.
                AppPreferences(context).setSpeakerMapConfirmed(true, app = speakerFamily == CallFamily.Family.APP)
                speakerMapNonce++
            },
            summaryState = sheetSummary,
            onSummarise = { SummaryScheduler.fromScreen(context, displayName) },
            onStopSummary = { SummaryScheduler.stopFromScreen(context, displayName) },
            onTranscribeAgain = if (row != null) ({ openTranscribeAgain(listOf(displayName)) }) else null,
            // Only a finished transcript opens here, so a queued or running row on this page is a re-run.
            transcribingAgainPercent = transcript?.transcript?.state
                ?.takeIf { it == TranscriptState.QUEUED || it == TranscriptState.RUNNING }
                ?.let { transcribingShown.percentFor(displayName) },
            // A running row carries its engine's id; a cloud one has no honest percent.
            transcribingAgainOnCloud = transcript?.transcript
                ?.takeIf { it.state == TranscriptState.RUNNING }
                ?.modelId?.let { CloudEndpoint.isCloudEngineId(it) } == true,
            onStopTranscribing = { TranscriptionStops.fromScreen(context, displayName) },
            callKey = displayName,
            previousCall = neighbours.first,
            nextCall = neighbours.second,
            onOpenCall = { next ->
                // The audio belongs to the call being left; moving on stops it, as leaving the page does.
                viewModel.stopPlayback()
                if (readingPresentation) readingFor = next else transcriptFor = next
            },
            followPlayback = followPlayback,
            onFollowPlaybackChange = { on ->
                followPlayback = on
                AppPreferences(context).setTranscriptFollowPlayback(on)
            },
        )
    }

    confirmDeleteFor?.let { displayName ->
        // The combined list, not uiState.recordings: a transcribe-only import is deliberately not in the
        // latter, so Delete on its own playback screen found no row and silently did nothing (review C156).
        // The delete itself already stops its transcription and removes its rows (TranscriptCascade).
        val row = libraryRecordings.firstOrNull { it.displayName == displayName }
        if (row == null) {
            confirmDeleteFor = null
        } else {
            TrashAwareDeleteCopies(
                item = row,
                name = RecordingLabel.of(row) ?: RecordingLabel.forName(displayName),
                onTrash = {
                    confirmDeleteFor = null
                    playbackFor = null
                    if (uiState.transcribeOnly.any { it.displayName == displayName }) {
                        // A "Transcribe only" import is its words: they go to the text trash (T4), restorable as a transcript.
                        TextTrashUndo.started(
                            com.baba.callvault.data.trash.DeleteChoice.TRASH,
                            LibraryTextDeleter.delete(
                                context, listOf(displayName), LibraryRowActions.Page.Transcripts,
                                com.baba.callvault.data.trash.DeleteChoice.TRASH,
                            ),
                        )
                    } else {
                        viewModel.deleteRecording(row, com.baba.callvault.data.trash.DeleteChoice.TRASH)
                    }
                },
                onPermanent = { action ->
                    confirmDeleteFor = null
                    // Leave the screen only once it is settled: the recording is about to stop
                    // existing, and the list is where the result belongs. Cancelling stays put.
                    playbackFor = null
                    deletePinned(action, onDeleteAll = { viewModel.deleteRecording(row) },
                        onDeletePinned = { viewModel.deletePinnedCopy(row, it) })
                },
                onDismiss = { confirmDeleteFor = null }
            )
        }
    }

    confirmTranscribe?.let { (displayName, estimateMs, language, audioMs) ->
        // Before this phone has timed a single run, the number comes from figures published for
        // other hardware — right to within a factor of two or three, which is not a promise worth
        // making to someone watching a progress bar. Say so plainly instead; every run after the
        // first quotes a measured figure.
        val isFirstRun = remember(displayName) {
            TranscriptionRouting.isFirstRun(AppPreferences(context))
        }
        // FULL is the usual notice; LONG_CALL_ONLY means the user turned the notice off, so only the
        // long-call line is shown, without the battery text or a second "Don't ask again".
        val showsBatteryNotice = remember(displayName) {
            LongTranscriptionWarning.confirmation(
                isCloud = false,
                isImport = ImportedRecording.isImported(displayName),
                confirmBeforeRun = AppPreferences(context).getTranscriptionConfirmBeforeRun(),
                audioMs = audioMs,
            ) != LongTranscriptionWarning.Confirmation.LONG_CALL_ONLY
        }
        TranscribeConfirmDialog(
            title = RecordingLabel.forDisplayName(libraryRecordings, displayName),
            estimate = estimateMs?.let { formatEstimate(it) },
            isFirstRun = isFirstRun,
            longCallLine = longCallLine(audioMs, estimateMs, isFirstRun),
            showsBatteryNotice = showsBatteryNotice,
            onDismiss = { confirmTranscribe = null },
            onConfirm = { dontAskAgain ->
                if (dontAskAgain) AppPreferences(context).setTranscriptionConfirmBeforeRun(false)
                confirmTranscribe = null
                enqueueTranscription(displayName, language)
            }
        )
    }

    confirmDriveOnly?.let { shown ->
        val service = remember(shown) { AppPreferences(context).getTranscriptionService() }
        val customName = stringResource(R.string.transcription_where_custom_service)
        com.baba.callvault.ui.common.DriveOnlyTranscribeDialog(
            title = RecordingLabel.forDisplayName(libraryRecordings, shown.name),
            sizeBytes = shown.sizeBytes,
            cloudServiceName = if (service.isCloud) (service.preset?.displayName ?: customName) else null,
            onDismiss = { confirmDriveOnly = null },
            onConfirm = {
                // The library may have changed while the dialog was open: the same facts go ahead, new facts ask again.
                val stillThere = libraryRecordings.any { it.displayName == shown.name }
                when (val decision = com.baba.callvault.transcription.DriveOnlyTap.decide(shown, driveOnlyPinnedOf(shown.name))) {
                    com.baba.callvault.transcription.DriveOnlyTap.Decision.Proceed -> {
                        confirmDriveOnly = null
                        proceedTranscription(shown.name)
                    }
                    is com.baba.callvault.transcription.DriveOnlyTap.Decision.Reask -> confirmDriveOnly = decision.now
                    com.baba.callvault.transcription.DriveOnlyTap.Decision.NotDriveOnly -> {
                        confirmDriveOnly = null
                        // Now on the phone: nothing to download, go on. Gone: nothing to start.
                        if (stillThere) proceedTranscription(shown.name)
                    }
                }
            },
        )
    }

    transcribeAgainFor?.let { names ->
        val services = remember(names) { TranscriptionRouting.readyServices(context) }
        // Per recording, so a batch's estimate pays each one's model load, as the real runs will.
        var durations by remember(names) { mutableStateOf<List<Long>?>(null) }
        var hasSummary by remember(names) { mutableStateOf(false) }
        LaunchedEffect(names) {
            durations = withContext(Dispatchers.IO) {
                names.map { name ->
                    libraryRecordings.firstOrNull { it.displayName == name }?.uri
                        ?.let { AudioDecoder.durationMs(context, it) } ?: 0L
                }
            }
            hasSummary = withContext(Dispatchers.IO) { TranscribeAgain.anyHasSummary(context, names) }
        }
        if (services.isEmpty()) {
            transcribeAgainFor = null
        } else {
            TranscribeAgainDialog(
                title = names.singleOrNull()?.let { RecordingLabel.forDisplayName(libraryRecordings, it) },
                count = names.size,
                languageSetting = AppPreferences(context).getTranscriptionLanguage(),
                services = services,
                estimateMsFor = { service ->
                    val prefs = AppPreferences(context)
                    durations?.filter { it > 0L }?.takeIf { it.isNotEmpty() }?.sumOf { ms ->
                        TranscriptionEstimate.estimateMs(audioMs = ms, cost = TranscriptionRouting.runCost(prefs, service))
                    }
                },
                hasSummary = hasSummary,
                onDismiss = { transcribeAgainFor = null },
                onConfirm = { language, service, deleteSummary ->
                    transcribeAgainFor = null
                    // NonCancellable: leaving the page mid-batch must not stop halfway, with some summaries
                    // deleted and their transcriptions never queued.
                    transcriptScope.launch {
                        withContext(NonCancellable) {
                            names.forEach { name ->
                                runCatching { TranscribeAgain.start(context, name, language, service, deleteSummary) }
                                    .onFailure { AppLogger.w("CV:TranscribeAgain", "Not started: ${it.message}") }
                            }
                        }
                    }
                },
            )
        }
    }

    askLanguageFor?.let { displayName ->
        TranscribeLanguageDialog(
            title = RecordingLabel.forDisplayName(libraryRecordings, displayName),
            setting = AppPreferences(context).getTranscriptionLanguage(),
            onDismiss = { askLanguageFor = null },
            onConfirm = { language ->
                askLanguageFor = null
                continueTranscription(displayName, language)
            }
        )
    }

    // A dialog rather than a toast, because every one of these is something the user has to do
    // differently next time — pick another file, choose a folder — and a toast that appears while
    // they are still looking at the picker's closing animation is a message nobody reads.
    // "Stay paired for good?" waits until no other Home dialog is open, so it never stacks on the What's new
    // note, the update prompt, the support appeal or a confirmation. Back / a tap outside is "no answer yet".
    val otherDialogOpen = updatePrompt != null || showSupport || showSupportAppeal || uiState.showWhatsNew ||
        showBulkDelete || mergeFor != null || unMergeFor != null || confirmDeleteFor != null ||
        deleteTranscriptFor != null || deleteSummaryFor != null || showLibraryBulkDelete || showModelMissing ||
        transcribeAgainFor != null || confirmTranscribe != null || askLanguageFor != null ||
        uiState.importRefusal != null || shareRequest != null || showTranscribingSheet ||
        isCoveredBySettings || HomeDialogGate.rowDialogsOpen > 0
    if (uiState.askKeepPaired && !otherDialogOpen) {
        LaunchedEffect(Unit) { viewModel.keepPairedShown() }
        AlertDialog(
            onDismissRequest = { viewModel.dismissKeepPaired() },
            title = { Text(stringResource(R.string.keep_paired_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.keep_paired_body))
                    Text(stringResource(R.string.keep_paired_note), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.answerStayPaired() }) { Text(stringResource(R.string.keep_paired_accept)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.answerKeepLimit() }) { Text(stringResource(R.string.keep_paired_decline)) }
            },
        )
    }
    if (uiState.keepPairedFailed && !otherDialogOpen && !uiState.askKeepPaired) {
        AlertDialog(
            onDismissRequest = { viewModel.keepPairedFailureSeen() },
            title = { Text(stringResource(R.string.keep_paired_title)) },
            text = { Text(stringResource(R.string.keep_paired_setting_failed)) },
            confirmButton = {
                TextButton(onClick = { viewModel.keepPairedFailureSeen() }) { Text(stringResource(R.string.general_ok)) }
            },
        )
    }

    uiState.importRefusal?.let { reason ->
        AlertDialog(
            onDismissRequest = { viewModel.importRefusalSeen() },
            title = { Text(stringResource(R.string.import_failed_title)) },
            text = { Text(stringResource(importRefusalMessage(reason))) },
            confirmButton = {
                TextButton(onClick = { viewModel.importRefusalSeen() }) {
                    Text(stringResource(R.string.general_ok))
                }
            }
        )
    }

    if (showModelMissing) {
        // Straight to the speech-model group, where the model is chosen and downloaded, rather than the top
        // of the drawer; the plain panel is only the fallback where there is no router (previews).
        val openGroup = LocalOpenSettingsGroup.current
        AlertDialog(
            onDismissRequest = { showModelMissing = false },
            title = { Text(stringResource(R.string.transcript_no_model_title)) },
            text = { Text(stringResource(R.string.transcript_no_model_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showModelMissing = false
                    if (openGroup != null) openGroup(SettingsGroup.TRANSCRIPTION_AND_SUMMARIES) else onOpenSettings()
                }) {
                    Text(stringResource(R.string.transcript_no_model_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { showModelMissing = false }) {
                    Text(stringResource(R.string.general_cancel))
                }
            }
        )
    }

    deleteTranscriptFor?.let { displayName ->
        val row = libraryRecordings.firstOrNull { it.displayName == displayName }
        val label = RecordingLabel.of(row) ?: RecordingLabel.forName(displayName)
        // Pinned to this name (G10 §7.2): a redo queued or running for it is cancelled by the delete (LibraryTextDeleter's
        // TRANSCRIPT cancel), and the dialog says so. Unknown (null, or not read yet) adds nothing.
        val redoOpen by produceState<Boolean?>(null, displayName) {
            value = com.baba.callvault.data.transcripts.TranscriptRedo.isOpen(context, displayName)
        }
        val redoNote = if (redoOpen == true) "\n\n" + stringResource(R.string.transcript_delete_confirm_redo) else ""
        val deleteTranscript = { choice: com.baba.callvault.data.trash.DeleteChoice ->
            TextTrashUndo.started(choice, LibraryTextDeleter.delete(context, listOf(displayName), LibraryRowActions.Page.Transcripts, choice))
            // Deleted, so there is nothing to go back to — and nothing left on the page that was
            // showing it, which is still composed underneath this dialog. Leaving it there would
            // hold a reader on a page whose text is being removed from under them, and leave the
            // audio playing on a screen that no longer has a reason to exist.
            reopenTranscriptAfterDelete = null
            if (readingFor == displayName) {
                viewModel.stopPlayback()
                readingFor = null
            }
            deleteTranscriptFor = null
        }
        // The only record of the call (a finished "Transcribe only" import, a transcript that outlived its recording): a
        // permanent delete must show today's warning, so layout B's "Delete permanently" goes on to that dialog (review M1).
        val isOnlyRecord = LibraryRowActions.forTranscript(TranscriptState.DONE, hasAudio = row != null).delete ==
            LibraryRowActions.DeleteMeaning.TranscriptAndNothingLeft
        val dismissTranscriptDelete = {
            deleteTranscriptFor = null
            transcriptFor = reopenTranscriptAfterDelete
            reopenTranscriptAfterDelete = null
        }
        // #539 (T1, T4): the trash first; today's dialog when the trash is off or "Always delete permanently".
        TrashAwareDelete(
            title = stringResource(R.string.transcript_delete_confirm_title),
            message = label + redoNote,
            count = 1,
            onTrash = { deleteTranscript(com.baba.callvault.data.trash.DeleteChoice.TRASH) },
            onPermanent = {
                if (isOnlyRecord) {
                    false
                } else {
                    deleteTranscript(com.baba.callvault.data.trash.DeleteChoice.PERMANENT)
                    true
                }
            },
            onDismiss = dismissTranscriptDelete,
            permanentDialog = { dismiss, confirmed -> DeleteRecordingDialog(
            name = label,
            title = stringResource(R.string.transcript_delete_confirm_title),
            // Two sentences, because the two cases are not the same act. With the recording still
            // there this destroys a copy of what was said and the audio can be read again; with it
            // gone — every finished "Transcribe only" import, and any transcript that outlived its
            // recording — the words ARE the item, and the reassuring half of the usual sentence
            // would be a lie told to somebody about to lose the only record of a conversation.
            message = if (isOnlyRecord) {
                stringResource(R.string.transcript_delete_confirm_message_text_only, label)
            } else {
                stringResource(R.string.transcript_delete_confirm_message, label)
            } + redoNote,
            onConfirm = {
                confirmed()
                deleteTranscript(com.baba.callvault.data.trash.DeleteChoice.PERMANENT)
            },
            onDismiss = dismiss,
        ) },
        )
    }

    deleteSummaryFor?.let { displayName ->
        val label = libraryTitleOf(displayName)
        val deleteSummary = { choice: com.baba.callvault.data.trash.DeleteChoice ->
            TextTrashUndo.started(choice, LibraryTextDeleter.delete(context, listOf(displayName), LibraryRowActions.Page.Summaries, choice))
            deleteSummaryFor = null
        }
        // #539 (T2): the trash first; today's dialog when the trash is off or "Always delete permanently".
        TrashAwareDelete(
            title = stringResource(R.string.library_summary_delete_confirm_title),
            message = label,
            count = 1,
            onTrash = { deleteSummary(com.baba.callvault.data.trash.DeleteChoice.TRASH) },
            onPermanent = { deleteSummary(com.baba.callvault.data.trash.DeleteChoice.PERMANENT); true },
            onDismiss = { deleteSummaryFor = null },
            permanentDialog = { dismiss, confirmed -> DeleteRecordingDialog(
            name = label,
            title = stringResource(R.string.library_summary_delete_confirm_title),
            // Says what survives, which here is everything else: the transcript the summary was
            // written from and the recording both stay, and a new summary is one tap away inside
            // the row's own reading view. Nothing about this delete is irreversible, and a
            // confirmation that implied otherwise would teach the user to distrust the ones that are.
            message = stringResource(R.string.library_summary_delete_confirm_message, label),
            onConfirm = {
                confirmed()
                deleteSummary(com.baba.callvault.data.trash.DeleteChoice.PERMANENT)
            },
            onDismiss = dismiss,
        ) },
        )
    }

    if (showLibraryBulkDelete && librarySelection.names.isNotEmpty()) {
        val picked = librarySelection.names.toList()
        val page = if (librarySelection.section == HomeSection.Summaries) {
            LibraryRowActions.Page.Summaries
        } else {
            LibraryRowActions.Page.Transcripts
        }
        // Counted here, against the catalog the page itself was drawn from, so the warning is about the rows actually picked
        // rather than about the page in general. Zero for Summaries by construction: deleting a summary never touches audio.
        val textOnlyCount = if (page == LibraryRowActions.Page.Summaries) 0 else picked.count { name ->
            libraryRecordings.none { it.displayName == name }
        }
        val deleteTexts = { choice: com.baba.callvault.data.trash.DeleteChoice ->
            // One at a time, in the order they were listed; each row its own transaction, on the process-level writer so
            // leaving the screen cannot stop the batch halfway (G11-A2). The TEXT only, never RecordingCatalog.removeName,
            // which would take the recording's note, tags and stars with it — from a page about words. The selection
            // is cleared by the result, after the commit, and keeps any row that could not be deleted (§2.3).
            TextTrashUndo.started(choice, LibraryTextDeleter.delete(context, picked, page, choice))
            showLibraryBulkDelete = false
        }
        // #539 (T3): the trash first; today's dialog when the trash is off or "Always delete permanently".
        TrashAwareDelete(
            title = if (page == LibraryRowActions.Page.Summaries) {
                pluralStringResource(R.plurals.library_bulk_delete_summaries_title, picked.size, picked.size)
            } else {
                pluralStringResource(R.plurals.library_bulk_delete_transcripts_title, picked.size, picked.size)
            },
            message = "",
            count = picked.size,
            onTrash = { deleteTexts(com.baba.callvault.data.trash.DeleteChoice.TRASH) },
            // Some picked rows are the only record of their call: today's dialog says how many before anything goes (review M1).
            onPermanent = {
                if (textOnlyCount > 0) {
                    false
                } else {
                    deleteTexts(com.baba.callvault.data.trash.DeleteChoice.PERMANENT)
                    true
                }
            },
            // Cancel keeps the selection: somebody who thought better of a delete has not thought
            // better of the forty rows they spent a minute picking.
            onDismiss = { showLibraryBulkDelete = false },
            permanentDialog = { dismiss, confirmed -> LibraryBulkDeleteDialog(
            page = page,
            count = picked.size,
            textOnlyCount = textOnlyCount,
            onConfirm = {
                confirmed()
                deleteTexts(com.baba.callvault.data.trash.DeleteChoice.PERMANENT)
            },
            onDismiss = dismiss,
        ) },
        )
    }
}

/**
 * What the SAF picker is asked to offer.
 *
 * The audio wildcard rather than the exact list [ImportableAudio] accepts, because a provider is
 * free to report a type of its own for a file it knows perfectly well — a WhatsApp voice note comes
 * back as `application/octet-stream` from more than one file manager, and naming exact types would
 * hide it from the picker entirely. The narrower check happens after the file is chosen, where a
 * refusal can say why.
 */
private const val IMPORT_MIME_FILTER = "audio/*"

// The sentence for a refused import — one per reason; "that didn't work" is what makes people retry
// — now lives in ShareImportScreen.kt, because the share sheet refuses the same files for the same
// reasons and a second set of wordings would be a second set to keep translated.

/**
 * Post-update "What's new" note: the last few releases, newest first, each labelled with its version.
 *
 * Per-release rather than per-feature. Updates are not always taken one at a time, and an earlier
 * design showed a single feature and let the rest go unmentioned.
 *
 * **The newest release is the only one written out, and it is written as one line per change.** It
 * used to be three releases of prose, and a reporter said plainly what that costs: a wall of text to
 * parse through, so people skip the notes entirely. Anyone who skipped a version still sees that they
 * did — the releases before this one keep their headline, which is one line each — and the whole
 * story stays a tap away in the release notes, where being thorough costs nobody anything.
 */
@Composable
private fun WhatsNewDialog(onDismiss: () -> Unit, onOpenSettings: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_whatsnew_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                val releases = ReleaseHighlights.recent()
                releases.firstOrNull()?.let { ReleaseNote(it) }
                releases.drop(1).forEach { EarlierReleaseLine(it) }
                FullReleaseNotesLink()
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_ok)) }
        },
        dismissButton = {
            TextButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.home_whatsnew_settings_cta))
            }
        },
    )
}

/** The newest release: version chip, headline, one line per change, and where to switch it on. */
@Composable
private fun ReleaseNote(release: ReleaseHighlight) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ReleaseHeadline(release)
        release.items?.let { items ->
            stringArrayResource(items).forEach { change -> ChangeLine(change) }
        }
        release.whereToFind?.let {
            Text(
                text = stringResource(it),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** A release the reader skipped: its headline only, so it is visible without being read. */
@Composable
private fun EarlierReleaseLine(release: ReleaseHighlight) {
    ReleaseHeadline(release)
}

/** The version chip and the headline, shared by both. */
@Composable
private fun ReleaseHeadline(release: ReleaseHighlight) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            text = release.version,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(release.title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** One change, as a bullet with a hanging indent so a line that wraps stays aligned. */
@Composable
private fun ChangeLine(text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            text = "\u2022",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Where the thorough version lives, for anyone who wants it. */
@Composable
private fun FullReleaseNotesLink() {
    val uriHandler = LocalUriHandler.current
    Text(
        text = stringResource(R.string.home_whatsnew_full_notes),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clickable { uriHandler.openUri(RELEASE_NOTES_URL) },
    )
}

/** The releases page rather than one tag, so it keeps working for whatever version is installed. */
private const val RELEASE_NOTES_URL = "https://github.com/madkongo/CallVault/releases"

/**
 * Dismissable confirmation shown once after an update lands ("CallVault updated to X.Y.Z"). Uses a
 * success (primary) tint with a check, and a close button that clears it for good.
 */
@Composable
private fun UpdatedBannerCard(version: String, onDismiss: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.home_updated_banner_text, version),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.general_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Shown once per user stop (Active apps -> Stop, or Force stop): a stopped app hears no calls, and the user who
 * pressed Stop was told nothing (BabApps item 115). Warning tint, closable; a later stop shows it again.
 */
@Composable
private fun StoppedByUserCard(onDismiss: () -> Unit) {
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.StopCircle,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.home_stopped_by_user_text),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.general_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Gentle advisory shown under the hero card when the Default USB Configuration is a DATA mode — locking
 * the screen mid-call can then stop recording. NOT a red "broken" state (recording works otherwise), so
 * it uses a soft warning tint. Tapping it applies the one-tap fix (set USB to "Charging only"); a spinner
 * replaces the action while that runs.
 */
@Composable
private fun UsbReliabilityAdvisoryCard(fixing: Boolean, blockedByRecording: Boolean, onFix: () -> Unit) {
    val accent = LocalCvBrand.current.warning
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
    CvCard(
        color = tinted,
        onClick = if (fixing) null else onFix,
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_usb_advisory_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        if (blockedByRecording) R.string.settings_usb_default_busy
                        else R.string.home_usb_advisory_text
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(10.dp))
            if (fixing) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    text = stringResource(R.string.home_usb_advisory_fix),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = accent,
                )
            }
        }
    }
}

/**
 * Slim banner shown under the hero card when a newer release is known. Tapping Update downloads,
 * verifies, and installs it (system confirm dialog may appear); while working the action shows a
 * small progress spinner. Auto-update users normally never see this — it appears only when the
 * silent path couldn't run (e.g. metered network or the shell being unavailable).
 */
@Composable
private fun UpdateBannerCard(
    tag: String,
    isInstalling: Boolean,
    progressPercent: Int,
    waiting: UpdateWait,
    downloaded: Boolean,
    onUseMobileData: () -> Unit,
    onUpdate: () -> Unit
) {
    val accent = MaterialTheme.colorScheme.primary
    val tinted = accent.copy(alpha = 0.08f).compositeOver(MaterialTheme.colorScheme.surface)
    // While installing: a subtitle tracks the phase. Downloading (percent -1..99, -1 = not yet
    // reported) shows the download label; only once the download completes (percent >= 100) does it
    // switch to "Installing…". A determinate bar during download, indeterminate before/after.
    // A job that has not started says what it waits for (W3-G17 3.4), never "Downloading 0%".
    val subtitle = when {
        !isInstalling -> stringResource(if (downloaded) R.string.home_update_banner_downloaded else R.string.home_update_banner_text)
        waiting == UpdateWait.WIFI -> stringResource(R.string.home_update_banner_waiting_wifi)
        waiting == UpdateWait.ROAMING -> stringResource(R.string.home_update_banner_waiting_roaming)
        progressPercent >= 100 -> stringResource(R.string.home_update_banner_installing)
        else -> stringResource(R.string.home_update_banner_downloading, progressPercent.coerceAtLeast(0))
    }
    CvCard(color = tinted, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.SystemUpdate,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_update_banner_title, tag.removePrefix("v")),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isInstalling && waiting == UpdateWait.NONE) {
                    Spacer(Modifier.height(6.dp))
                    if (progressPercent in 0..99) {
                        LinearProgressIndicator(
                            progress = { progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            if (isInstalling && waiting == UpdateWait.WIFI) {
                TextButton(onClick = onUseMobileData) {
                    Text(stringResource(R.string.home_update_banner_use_mobile))
                }
            } else if (isInstalling && waiting == UpdateWait.NONE) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else if (!isInstalling) {
                TextButton(onClick = onUpdate) {
                    Text(stringResource(R.string.home_update_banner_button))
                }
            }
        }
    }
}

/**
 * A compact, tappable "♥ Support" pill shown next to the app title. Opens the Support dialog
 * (Donate dropdown) — an optional, low-key donation entry point that keeps the status card and the
 * recordings list uncluttered. The matching, more explicit ask lives in Settings → About.
 */
/**
 * The tucked-away Telegram invite. Deliberately quieter than [SupportPill]: it is a way back to something
 * the user has already seen, not a second thing asking for their attention.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CommunityPill(onClick: () -> Unit, onLongClick: () -> Unit) {
    val accent = LocalCvBrand.current.accent
    Surface(
        shape = CircleShape,
        color = accent.copy(alpha = 0.12f),
        modifier = Modifier.clip(CircleShape).combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Send,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.home_community_pill),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = accent,
            )
        }
    }
}

@Composable
private fun SupportPill(onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = accent.copy(alpha = 0.12f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Favorite,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.home_support_pill),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = accent,
            )
        }
    }
}

/** The hero card's tone for a status. Top level so that the optional-permission cards (amber) can stay out of the way of a red card (design W3-G08 §3.2). */
internal fun heroTone(status: HomeViewModel.HomeStatus): CvTone {
    return when (status) {
        HomeViewModel.HomeStatus.READY -> CvTone.Success
        HomeViewModel.HomeStatus.NOT_PAIRED -> CvTone.Warning
        HomeViewModel.HomeStatus.NO_FOLDER -> CvTone.Error
        // Error: calls are kept inside CallVault, and lost if the app is uninstalled before a folder is chosen.
        HomeViewModel.HomeStatus.FOLDER_UNAVAILABLE -> CvTone.Error
        HomeViewModel.HomeStatus.DEV_OPTIONS_OFF -> CvTone.Error
        HomeViewModel.HomeStatus.UPDATE_REGRANT_NEEDED -> CvTone.Warning
        // Error: with the pairing gone the recorder cannot be restarted, so the next call can be missed.
        HomeViewModel.HomeStatus.PAIRING_LOST -> CvTone.Error
        // Error, not Warning: the recorder is down and the next call will be missed.
        HomeViewModel.HomeStatus.RECOVERY_STUCK -> CvTone.Error
        // Error: the recorder is down and cannot start without Wi-Fi, so the next call would be missed.
        HomeViewModel.HomeStatus.NEEDS_WIFI, HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED, HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL, HomeViewModel.HomeStatus.HANDOVER_NEEDS_WIFI -> CvTone.Error
        // Error: the recorder is down and nothing can restart it until the switch is back on.
        HomeViewModel.HomeStatus.WD_OFF_BY_USER, HomeViewModel.HomeStatus.WD_OFF_BY_USER_USB_ON, HomeViewModel.HomeStatus.WD_OFF_ASKING -> CvTone.Error
        // Error: the recorder is down and Samsung Auto Blocker undoes every attempt to restart it.
        HomeViewModel.HomeStatus.AUTO_BLOCKER, HomeViewModel.HomeStatus.AUTO_BLOCKER_MAYBE -> CvTone.Error
        // Error: the next call will not be recorded until the exemption is granted.
        HomeViewModel.HomeStatus.BATTERY_EXEMPTION_NEEDED -> CvTone.Error
        // Error: while the toggle is off both sides of every call are silenced.
        HomeViewModel.HomeStatus.MIC_OFF -> CvTone.Error
        // Error: CallVault cannot see phone calls until the permission is back (N2-020).
        HomeViewModel.HomeStatus.PHONE_PERMISSION_OFF -> CvTone.Error
        // Warning: nothing has failed yet; the next call may not be recorded.
        HomeViewModel.HomeStatus.BATTERY_EXEMPTION_ADVISED, HomeViewModel.HomeStatus.SHIZUKU_NOT_ANSWERING -> CvTone.Warning
        // Error for the same reason: with Shizuku stopped nothing can record, and it stops on every
        // reboot — this is the state a Shizuku user will meet most often and must not read as cosmetic.
        HomeViewModel.HomeStatus.SHIZUKU_NOT_READY -> CvTone.Error
        // Error: the recorder is down and the next call will be missed (G07-B §3.3).
        HomeViewModel.HomeStatus.WIFI_ALLOW_PROMPT, HomeViewModel.HomeStatus.NO_DEBUGGING, HomeViewModel.HomeStatus.SHIZUKU_NO_BIND,
        HomeViewModel.HomeStatus.SHIZUKU_KILLED, HomeViewModel.HomeStatus.RECORDER_DOWN -> CvTone.Error
        // G04-E: a call now would not be recorded (needs the user's tap, or an unreadable network): Error; no Wi-Fi is a Warning, checking is in progress.
        HomeViewModel.HomeStatus.ARMED_NEEDS_ALLOW, HomeViewModel.HomeStatus.ARMED_NETWORK_UNREADABLE -> CvTone.Error
        HomeViewModel.HomeStatus.ARMED_NO_WIFI -> CvTone.Warning
        HomeViewModel.HomeStatus.ARMED_CHECKING -> CvTone.Neutral
        // The user's own choice, not a problem — a calm, neutral pill.
        HomeViewModel.HomeStatus.STOPPED -> CvTone.Neutral
        // Warming up — in progress, neutral while it settles.
        HomeViewModel.HomeStatus.STARTING -> CvTone.Neutral
        // A call is being recorded: calm, in progress.
        HomeViewModel.HomeStatus.RECORDING, HomeViewModel.HomeStatus.RECORDING_PAUSED -> CvTone.Neutral
    }
}

/**
 * The flagship hero status banner. READY uses a confident teal-tinted surface with a check;
 * problem states use a warm warning/coral tint with a warning glyph, making the call to action
 * unmistakable.
 */
@Composable
private fun HeroStatusCard(
    status: HomeViewModel.HomeStatus,
    health: SetupHealth,
    mode: PrivilegedMode,
    onAction: (() -> Unit)? = null,
    suggestionOverride: String? = null,
    onSetRecordingState: ((RecordingState) -> Unit)? = null,
) {
    // A live recording gets its own red, animated card (design B); everything else is the normal hero.
    if (status == HomeViewModel.HomeStatus.RECORDING || status == HomeViewModel.HomeStatus.RECORDING_PAUSED) {
        com.baba.callvault.ui.common.RecordingStatusCard(status, mode, onAction, onSetRecordingState)
        return
    }
    val brand = LocalCvBrand.current
    // Off is the user's own choice, not a fault — show it calmly (neutral), never as a warning.
    val isUserOff = status == HomeViewModel.HomeStatus.STOPPED
    // Warming up after a Start: in progress, not a fault — also calm/neutral, never a warning.
    val isStarting = status == HomeViewModel.HomeStatus.STARTING || status == HomeViewModel.HomeStatus.RECORDING || status == HomeViewModel.HomeStatus.RECORDING_PAUSED
    // A healthy setup that has never been proved still reads as ready; only a real problem flips the card.
    val showsProblem = !isUserOff && !isStarting && (!status.isReady || health.isProblem)
    val accent: Color = when {
        isUserOff || isStarting -> MaterialTheme.colorScheme.onSurfaceVariant
        showsProblem -> brand.warning
        else -> MaterialTheme.colorScheme.primary
    }
    val icon: ImageVector = when {
        status == HomeViewModel.HomeStatus.STOPPED -> Icons.Filled.StopCircle
        status == HomeViewModel.HomeStatus.STARTING -> Icons.Filled.Sync
        status == HomeViewModel.HomeStatus.RECORDING -> Icons.Filled.Mic
        status == HomeViewModel.HomeStatus.RECORDING_PAUSED -> Icons.Filled.Mic
        showsProblem -> Icons.Filled.WarningAmber
        else -> Icons.Filled.CheckCircle
    }
    val tone = heroTone(status)
    val pillText = when (status) {
        HomeViewModel.HomeStatus.READY -> stringResource(R.string.home_hero_pill_ready)
        HomeViewModel.HomeStatus.NOT_PAIRED -> stringResource(R.string.home_hero_pill_not_paired)
        HomeViewModel.HomeStatus.NO_FOLDER -> stringResource(R.string.home_hero_pill_no_folder)
        HomeViewModel.HomeStatus.FOLDER_UNAVAILABLE -> stringResource(R.string.home_hero_pill_folder_gone)
        HomeViewModel.HomeStatus.DEV_OPTIONS_OFF -> stringResource(R.string.home_hero_pill_dev_options_off)
        HomeViewModel.HomeStatus.UPDATE_REGRANT_NEEDED -> stringResource(R.string.home_hero_pill_update_regrant)
        HomeViewModel.HomeStatus.PAIRING_LOST -> stringResource(R.string.home_hero_pill_recovery_stuck)
        HomeViewModel.HomeStatus.RECOVERY_STUCK -> stringResource(R.string.home_hero_pill_recovery_stuck)
        HomeViewModel.HomeStatus.NEEDS_WIFI, HomeViewModel.HomeStatus.NEEDS_WIFI_RESTARTED, HomeViewModel.HomeStatus.NEEDS_WIFI_UNTIL, HomeViewModel.HomeStatus.HANDOVER_NEEDS_WIFI -> stringResource(R.string.home_hero_pill_recovery_stuck)
        HomeViewModel.HomeStatus.WD_OFF_BY_USER, HomeViewModel.HomeStatus.WD_OFF_BY_USER_USB_ON, HomeViewModel.HomeStatus.WD_OFF_ASKING -> stringResource(R.string.home_hero_pill_recovery_stuck)
        HomeViewModel.HomeStatus.AUTO_BLOCKER, HomeViewModel.HomeStatus.AUTO_BLOCKER_MAYBE -> stringResource(R.string.home_hero_pill_recovery_stuck)
        HomeViewModel.HomeStatus.BATTERY_EXEMPTION_NEEDED -> stringResource(R.string.home_hero_pill_recovery_stuck)
        HomeViewModel.HomeStatus.MIC_OFF -> stringResource(R.string.home_hero_pill_mic_off)
        HomeViewModel.HomeStatus.PHONE_PERMISSION_OFF -> stringResource(R.string.home_hero_pill_phone_off)
        HomeViewModel.HomeStatus.BATTERY_EXEMPTION_ADVISED -> stringResource(R.string.home_hero_pill_battery_setting)
        HomeViewModel.HomeStatus.SHIZUKU_NOT_READY -> stringResource(R.string.home_hero_pill_shizuku)
        HomeViewModel.HomeStatus.WIFI_ALLOW_PROMPT, HomeViewModel.HomeStatus.ARMED_NEEDS_ALLOW -> stringResource(R.string.home_hero_pill_wifi_allow)
        HomeViewModel.HomeStatus.ARMED_NO_WIFI, HomeViewModel.HomeStatus.ARMED_NETWORK_UNREADABLE, HomeViewModel.HomeStatus.SHIZUKU_NOT_ANSWERING -> stringResource(R.string.home_hero_pill_recorder_down)
        HomeViewModel.HomeStatus.ARMED_CHECKING -> stringResource(R.string.home_hero_pill_starting)
        HomeViewModel.HomeStatus.NO_DEBUGGING -> stringResource(R.string.home_hero_pill_no_debugging)
        HomeViewModel.HomeStatus.SHIZUKU_NO_BIND -> stringResource(R.string.home_hero_pill_shizuku_no_bind)
        HomeViewModel.HomeStatus.SHIZUKU_KILLED -> stringResource(R.string.home_hero_pill_shizuku_killed)
        HomeViewModel.HomeStatus.RECORDER_DOWN -> stringResource(R.string.home_hero_pill_recorder_down)
        HomeViewModel.HomeStatus.STOPPED -> stringResource(R.string.home_hero_pill_stopped)
        HomeViewModel.HomeStatus.STARTING -> stringResource(R.string.home_hero_pill_starting)
        HomeViewModel.HomeStatus.RECORDING -> stringResource(R.string.recording_notification_title)
        HomeViewModel.HomeStatus.RECORDING_PAUSED -> stringResource(R.string.recording_toast_paused)
    }

    // Subtle accent-tinted surface so the banner reads as a confident state, not a stock card.
    val tinted = accent.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)

    CvCard(color = tinted, onClick = onAction, contentPadding = PaddingValues(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_hero_status_label).uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(status.titleResId),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = if (status.isReady) healthMessage(health) else suggestionOverride ?: stringResource(status.suggestionResId),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(14.dp))
        CvStatusPill(
            text = stringResource(
                R.string.home_hero_pill_with_mode,
                pillText,
                stringResource(
                    if (mode.needsShizuku) R.string.home_mode_badge_shizuku
                    else R.string.home_mode_badge_standalone
                ),
            ),
            tone = tone,
        )
        // The master recording On/Off control. One button on the hero card so it sits exactly where the
        // user looks to see whether recording is on. Stop tears the recorder down and takes the persistent
        // notification away; Start brings it back. Covers carrier AND VoIP, and survives a reboot.
        if (onSetRecordingState != null) {
            Spacer(Modifier.height(14.dp))
            when (status) {
                // Off: one button to turn it back on.
                HomeViewModel.HomeStatus.STOPPED ->
                    CvPrimaryButton(stringResource(R.string.home_recording_start), { onSetRecordingState(RecordingState.ACTIVE) }, leadingIcon = Icons.Filled.PlayArrow)
                // Any state where recording is on (ready, or a fixable setup state): one button to turn it off.
                else ->
                    CvSecondaryButton(stringResource(R.string.home_recording_stop), { onSetRecordingState(RecordingState.STOPPED) }, leadingIcon = Icons.Filled.StopCircle)
            }
        }
    }
}

/**
 * The card's second line when nothing is blocking: what real calls proved. The happy path stays plain —
 * a byte count appears only in the empty-recording failure, never as reassurance.
 */
@Composable
private fun healthMessage(health: SetupHealth): String {
    // Read the ticking clock so the phrasing below re-renders as time passes. Without it the line is
    // computed once and frozen: a card left on screen still read "0 minutes ago" three minutes after
    // the call, because an unchanged SetupHealth means no state change and so no recomposition.
    val now = tickingNow()
    return when (health) {
        is SetupHealth.Verified ->
            if (now - health.atMillis < DateUtils.MINUTE_IN_MILLIS) {
                stringResource(R.string.home_health_verified_just_now)
            } else {
                stringResource(R.string.home_health_verified, relativeTime(health.atMillis))
            }
        is SetupHealth.Unverified -> stringResource(R.string.home_health_unverified)
        // A call with a takeover gap says so on the card, in the app, whatever the notification did (G02-D2, r3 H3); the other unchecked calls keep their line.
        is SetupHealth.RecordedUnchecked -> when {
            health.gapSeconds > 0 -> stringResource(if (health.gapUnchecked) R.string.g02d2_gap_unchecked_text else R.string.g02d2_gap_text, health.gapSeconds)
            health.phoneLevel -> stringResource(R.string.home_health_recorded_unchecked_phone)
            else -> stringResource(R.string.home_health_recorded_unchecked)
        }
        is SetupHealth.StaleAfterChange -> stringResource(R.string.home_health_setup_changed)
        is SetupHealth.CallNotRecorded -> {
            val missed = health.label?.let {
                stringResource(R.string.home_health_call_not_recorded, relativeTime(health.atMillis), it)
            } ?: stringResource(R.string.home_health_call_not_recorded_unnamed, relativeTime(health.atMillis))
            // #71: when Android says the app had been force-stopped, that is the cause, and the user can fix it.
            val context = LocalContext.current
            callMissLine(missed, health.atMillis, context)
        }
        is SetupHealth.CallMissedNotReady -> {
            // Named per prerequisite so the card states the actual, user-owned cause instead of
            // reading as the unexplained CallNotRecorded case above.
            val (named, unnamed) = when (health.prerequisite) {
                // FOLDER_UNAVAILABLE is never recorded as a miss (the call is kept); named like a missing folder if it were.
                Prerequisite.RECORDING_FOLDER, Prerequisite.FOLDER_UNAVAILABLE ->
                    R.string.home_health_missed_recording_folder to R.string.home_health_missed_recording_folder_unnamed
                Prerequisite.ADB_PAIRING ->
                    R.string.home_health_missed_adb_pairing to R.string.home_health_missed_adb_pairing_unnamed
                Prerequisite.DEVELOPER_OPTIONS ->
                    R.string.home_health_missed_developer_options to R.string.home_health_missed_developer_options_unnamed
                Prerequisite.SECURE_SETTINGS_GRANT ->
                    R.string.home_health_missed_secure_settings to R.string.home_health_missed_secure_settings_unnamed
                Prerequisite.SHIZUKU, Prerequisite.SHIZUKU_NOT_ANSWERING ->
                    R.string.home_health_missed_shizuku to R.string.home_health_missed_shizuku_unnamed
            }
            health.label?.let { stringResource(named, it) } ?: stringResource(unnamed)
        }
        // N16/N16b: a failed call names itself by its time when known, because "your last call" may well be a later
        // one that recorded fine. The time sits in parentheses so no language glues a suffix to it.
        is SetupHealth.LastCallFailed -> if (health.reason == FailureReason.CUT_OFF_CRASH) {
            // CallVault itself crashed: say so, and how much of the call the saved part holds (BabApps item 104).
            stringResource(
                R.string.home_health_failed_crashed,
                if (health.savedMillis > 0L) CutOffRescuePolicy.savedLengthLabel(health.savedMillis) else "?",
            )
        } else {
            val callAt = health.callAtMillis
            val oneSided = when {
                !DeviceInfo.isVivo() -> OneSidedKind.PLAIN
                DeviceInfo.isVivoWithoutInAppRecording() -> OneSidedKind.VIVO_OVERSEAS
                else -> OneSidedKind.VIVO
            }
            val res = FailedCallWording.stringRes(health.reason, callAt != null, oneSided)
            if (callAt != null) {
                val flags = DateUtils.FORMAT_SHOW_TIME or
                    if (DateUtils.isToday(callAt)) 0 else (DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
                stringResource(res, DateUtils.formatDateTime(LocalContext.current, callAt, flags))
            } else stringResource(res)
        }
    }
}

/**
 * Wall-clock time that advances while the card is on screen, so a relative phrase ages instead of
 * freezing at whatever it said when it was first drawn. Ticks once a minute — the finest resolution
 * any of these lines actually shows.
 */
@Composable
private fun tickingNow(): Long {
    val now by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            delay(DateUtils.MINUTE_IN_MILLIS)
            value = System.currentTimeMillis()
        }
    }
    return now
}

/** "2 hours ago", "Yesterday 18:44" — the platform's own phrasing, so it is localised for free. */
@Composable
private fun relativeTime(atMillis: Long): String = DateUtils.getRelativeDateTimeString(
    LocalContext.current, atMillis, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0
).toString()

/** One selectable entry inside a filter chip's dropdown menu. */
private data class FilterOption<T>(val value: T, val label: String)

/**
 * One sideways-scrolling row of compact, content-sized filter chips — one per facet
 * (Sort / Source / Direction / Tag / Date). The row never wraps to a second line, so the list
 * starts at the same height whatever the language; chips beyond the edge are reached by
 * scrolling it. Each chip never wraps internally (single line, sized to content) and
 * opens a [DropdownMenu] of that facet's options. The Contact and Date facets are populated
 * dynamically from the currently loaded recordings.
 */
@Composable
private fun RecordingFilterBar(
    sourceFilter: SourceFilter,
    directionFilter: DirectionFilter,
    dateFilter: String?,
    availableDates: List<String>,
    tagFilter: String?,
    availableTags: List<String>,
    appFilter: String?,
    appOptions: List<AppFilterOption>,
    onAppFilterChange: (String?) -> Unit,
    onTagFilterChange: (String?) -> Unit,
    favouritesOnly: Boolean,
    hasFavourites: Boolean,
    onFavouritesOnlyChange: (Boolean) -> Unit,
    onSourceFilterChange: (SourceFilter) -> Unit,
    onDirectionFilterChange: (DirectionFilter) -> Unit,
    onDateFilterChange: (String?) -> Unit,
    sortOrder: RecordingSort,
    onSortChange: (RecordingSort) -> Unit,
) {
    // Sort options + current value label. First in the row because it reorders the whole list rather
    // than narrowing it; active (tinted) whenever it is not the default newest-first.
    val sortOptions = listOf(
        FilterOption(RecordingSort.NEWEST, stringResource(R.string.home_sort_newest)),
        FilterOption(RecordingSort.OLDEST, stringResource(R.string.home_sort_oldest)),
        FilterOption(RecordingSort.NAME, stringResource(R.string.home_sort_name)),
        FilterOption(RecordingSort.LONGEST, stringResource(R.string.home_sort_longest)),
    )
    val sortValueLabel = sortOptions.first { it.value == sortOrder }.label
    // Source facet options + current value label.
    val sourceOptions = listOf(
        FilterOption(SourceFilter.ALL, stringResource(R.string.home_filter_source_all)),
        FilterOption(SourceFilter.LOCAL, stringResource(R.string.home_filter_source_local)),
        FilterOption(SourceFilter.DRIVE, stringResource(R.string.home_filter_source_drive))
    )
    val sourceValueLabel = sourceOptions.first { it.value == sourceFilter }.label

    // Direction facet options + current value label.
    val directionOptions = listOf(
        FilterOption(DirectionFilter.ALL, stringResource(R.string.home_filter_direction_all)),
        FilterOption(DirectionFilter.INCOMING, stringResource(R.string.home_filter_direction_incoming)),
        FilterOption(DirectionFilter.OUTGOING, stringResource(R.string.home_filter_direction_outgoing))
    )
    val directionValueLabel = directionOptions.first { it.value == directionFilter }.label

    // Date facet: dropdown keeps "All dates"; the chip itself shows the compact "All".
    val allDatesLabel = stringResource(R.string.home_filter_date_all)
    val allDatesShort = stringResource(R.string.home_filter_date_all_short)
    val dateOptions = buildList<FilterOption<String?>> {
        add(FilterOption(null, allDatesLabel))
        availableDates.forEach { add(FilterOption(it, it)) }
    }
    val dateValueLabel = dateFilter ?: allDatesShort

    // Tag facet. Absent entirely until at least one tag exists: a chip reading "Tag: All" on a
    // library with no tags is a control that can only ever do nothing.
    val allTagsLabel = stringResource(R.string.home_filter_tag_all)
    val allTagsShort = stringResource(R.string.home_filter_tag_all_short)
    val tagOptions = buildList<FilterOption<String?>> {
        add(FilterOption(null, allTagsLabel))
        availableTags.forEach { add(FilterOption(it, it)) }
    }
    val tagValueLabel = tagFilter ?: allTagsShort

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Only once something is starred. Before that the chip would be a control whose every use
        // produces an empty list, sitting at the head of a row people read on every visit.
        if (hasFavourites) {
            ToggleFilterChip(
                text = stringResource(R.string.home_filter_favourites_chip),
                active = favouritesOnly,
                onToggle = { onFavouritesOnlyChange(!favouritesOnly) }
            )
        }
        FilterChip(
            text = stringResource(R.string.home_sort_chip, sortValueLabel),
            active = sortOrder != RecordingSort.NEWEST,
            options = sortOptions,
            selected = sortOrder,
            onSelected = onSortChange
        )
        FilterChip(
            text = stringResource(R.string.home_filter_source_chip, sourceValueLabel),
            active = sourceFilter != SourceFilter.ALL,
            options = sourceOptions,
            selected = sourceFilter,
            onSelected = onSourceFilterChange
        )
        FilterChip(
            text = stringResource(R.string.home_filter_direction_chip, directionValueLabel),
            active = directionFilter != DirectionFilter.ALL,
            options = directionOptions,
            selected = directionFilter,
            onSelected = onDirectionFilterChange
        )
        if (availableTags.isNotEmpty()) {
            FilterChip(
                text = stringResource(R.string.home_filter_tag_chip, tagValueLabel),
                active = tagFilter != null,
                options = tagOptions,
                selected = tagFilter,
                onSelected = onTagFilterChange
            )
        }
        // Only once at least two kinds of call are present: with one kind the chip could only ever do nothing (G11 §3.4, #428 part 4).
        if (appOptions.size > 1 || appFilter != null) {
            val appChoices = appFilterChoices(appOptions, appFilter)
            FilterChip(
                text = stringResource(R.string.home_filter_app_chip, appChoices.valueLabel),
                active = appFilter != null,
                options = appChoices.options.map { FilterOption(it.key, it.label) },
                selected = appFilter,
                onSelected = onAppFilterChange
            )
        }
        FilterChip(
            text = stringResource(R.string.home_filter_date_chip, dateValueLabel),
            active = dateFilter != null,
            options = dateOptions,
            selected = dateFilter,
            onSelected = onDateFilterChange
        )
    }
}

/**
 * A single compact filter chip + its dropdown. Sized to its content with a single, ellipsized line
 * (never wraps). When [active] (a non-default value is selected) it fills with a teal tint so the
 * user can see at a glance which facets are narrowing the list.
 */
@Composable
private fun <T> FilterChip(
    text: String,
    active: Boolean,
    options: List<FilterOption<T>>,
    selected: T,
    onSelected: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    val containerColor =
        if (active) primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant
    val contentColor =
        if (active) primary else MaterialTheme.colorScheme.onSurfaceVariant
    val borderColor =
        if (active) primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant

    Box {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(containerColor)
                .border(1.dp, borderColor, CircleShape)
                .clickable { expanded = true }
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(2.dp))
            Icon(
                imageVector = Icons.Filled.ArrowDropDown,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp)
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = option.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (option.value == selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelected(option.value)
                    }
                )
            }
        }
    }
}

/**
 * A filter chip for a facet with exactly two states, toggled by a single tap.
 *
 * Deliberately not a [FilterChip] with an "All / Starred only" dropdown: that is two taps and a menu
 * to express a boolean. It carries the same fill, border and tint as an active [FilterChip] so the
 * row still reads as one set of controls, and swaps the dropdown caret for the star itself.
 */
@Composable
private fun ToggleFilterChip(
    text: String,
    active: Boolean,
    onToggle: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val containerColor =
        if (active) primary.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant
    val contentColor =
        if (active) primary else MaterialTheme.colorScheme.onSurfaceVariant
    val borderColor =
        if (active) primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(containerColor)
            .border(1.dp, borderColor, CircleShape)
            .clickable(onClick = onToggle)
            .padding(start = 10.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (active) Icons.Filled.Star else Icons.Filled.StarBorder,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * A small, subtle pill indicating where a recording is stored: a smartphone glyph for LOCAL, a
 * cloud glyph for DRIVE, and both glyphs for BOTH. Uses a muted/teal tone to stay clean within the row.
 */
@Composable
private fun StorageGlyphs(
    icons: RecordingCardLogic.StorageIcons,
    label: String,
    palette: CardPalette,
) {
    // Glyphs only, after the name: green phone + cloud = both places, grey phone = this phone only,
    // blue cloud = Drive only. The label is the accessible name, which says where it is kept.
    Row(
        modifier = Modifier.semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically
    ) {
        icons.phone?.let {
            Icon(
                imageVector = Icons.Filled.Smartphone,
                contentDescription = null,
                tint = palette.storageColor(it),
                modifier = Modifier.size(BADGE_GLYPH_SIZE)
            )
        }
        if (icons.phone != null && icons.cloud != null) Spacer(Modifier.width(3.dp))
        icons.cloud?.let {
            Icon(
                imageVector = Icons.Filled.Cloud,
                contentDescription = null,
                tint = palette.storageColor(it),
                modifier = Modifier.size(BADGE_GLYPH_SIZE)
            )
        }
    }
}

/** The card's own colours, picked for contrast on a light or a dark surface. */
private class CardPalette(private val dark: Boolean, private val neutral: Color) {
    val green = if (dark) Color(0xFF4ADE80) else Color(0xFF1E8E4A)
    val blue = if (dark) Color(0xFF6CB8F5) else Color(0xFF1B7AC2)
    val directionIn = if (dark) Color(0xFF7AB4FF) else Color(0xFF1E64C8)
    val directionOut = if (dark) Color(0xFFFFB066) else Color(0xFFC25E00)
    val gold = if (dark) Color(0xFFFFC83D) else Color(0xFFE0A100)

    fun appColor(tone: RecordingCardLogic.AppTone): Color = when (tone) {
        RecordingCardLogic.AppTone.WHATSAPP -> green
        RecordingCardLogic.AppTone.TELEGRAM -> blue
        RecordingCardLogic.AppTone.NEUTRAL -> neutral
    }

    fun storageColor(tone: RecordingCardLogic.StorageTone): Color = when (tone) {
        RecordingCardLogic.StorageTone.GREEN -> green
        RecordingCardLogic.StorageTone.BLUE -> blue
        RecordingCardLogic.StorageTone.GREY -> neutral
    }
}

@Composable
private fun rememberCardPalette(): CardPalette {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    return remember(dark, neutral) { CardPalette(dark, neutral) }
}

/** The contact's photo in a circle, or the initial (or a call glyph) on a tinted circle. */
@Composable
private fun ContactAvatar(
    photo: android.graphics.Bitmap?,
    initial: String?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    if (photo != null) {
        Image(
            bitmap = remember(photo) { photo.asImageBitmap() },
            contentDescription = null,
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = modifier
        )
    } else {
        Box(modifier = modifier.background(accent.copy(alpha = 0.15f), CircleShape), contentAlignment = Alignment.Center) {
            if (initial != null) {
                Text(
                    text = initial,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = accent
                )
            } else {
                // An unknown caller has no initial; a glyph is honest about not knowing who this was.
                Icon(
                    imageVector = Icons.Filled.Call,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

/** The card for a search or filters that leave nothing, with the one button that undoes them. */
@Composable
private fun NoMatchesCard(title: String, hint: String?, actionLabel: String, onAction: () -> Unit) {
    CvCard(contentPadding = PaddingValues(vertical = 28.dp, horizontal = 24.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            if (hint != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(12.dp))
            // Colours stated: a default text button is not guaranteed to be on-brand in this theme.
            TextButton(
                onClick = onAction,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
            ) { Text(actionLabel) }
        }
    }
}

/**
 * Opens the contact in the phone's contacts app; for a number nobody has, opens the system "create or
 * add to a contact" screen with the number filled in. Never throws: a phone with no contacts app does
 * nothing.
 */
private fun openContactOrAdd(context: android.content.Context, contactUri: Uri?, number: String?) {
    val intent = when {
        contactUri != null -> Intent(Intent.ACTION_VIEW, contactUri)
        !number.isNullOrBlank() -> Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
            type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
            putExtra(ContactsContract.Intents.Insert.PHONE, number)
        }
        else -> return
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No contacts app installed: nothing to open.
    } catch (e: SecurityException) {
        AppLogger.w("RecordingRow", "Contacts app refused the intent: ${e.message}")
    }
}

/** The play pill: "▶ 0:42" filling the card's width; spinner while loading, pause while playing. */
@Composable
private fun PlayPill(
    isActive: Boolean,
    playback: RecordingPlaybackController.PlaybackState,
    durationText: String?,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val isLoading = isActive && playback.phase == RecordingPlaybackController.Phase.LOADING
    val isPlaying = isActive && playback.phase == RecordingPlaybackController.Phase.PLAYING
    val description = stringResource(
        when {
            isPlaying -> R.string.home_player_pause
            isActive && playback.phase == RecordingPlaybackController.Phase.PAUSED -> R.string.home_player_play
            else -> R.string.home_play_recording
        }
    )
    Row(
        modifier = modifier
            .height(ROW_ACTION_SIZE)
            .clip(RoundedCornerShape(ROW_ACTION_SIZE / 2))
            // Same tint playing or not: only the glyph changes.
            .background(primary.copy(alpha = 0.14f))
            .clickable(enabled = enabled, onClickLabel = description, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = primary)
        } else {
            Icon(
                imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = primary,
                modifier = Modifier.size(24.dp)
            )
        }
        if (durationText != null) {
            Spacer(Modifier.width(6.dp))
            Text(
                text = durationText,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = primary,
                maxLines = 1
            )
        }
    }
}

/** "Today 13:41", then the SIM label and the merged-from count when there are any. */
@Composable
private fun buildCardMeta(item: RecordingItem, mergedPartCount: Int): String {
    val parts = buildList {
        formatWhenCompact(item)?.let { add(it) }
        item.simLabel?.let { add(it) }
        if (mergedPartCount > 1) {
            add(pluralStringResource(R.plurals.merge_row_badge, mergedPartCount, mergedPartCount))
        }
    }
    return parts.joinToString(" · ")
}

/** Friendly centered empty state shown when there are no recordings yet. */
@Composable
private fun EmptyRecordings() {
    CvCard(contentPadding = PaddingValues(vertical = 36.dp, horizontal = 24.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(30.dp)
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.home_recordings_empty_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.home_recordings_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * What a confirmed delete should remove. Drives both the confirm dialog message and the action:
 *  - [All]        — every same-named copy (delete-both, BOTH rows' main delete).
 *  - [Single]     — a single-source row's only copy (generic message).
 *  - [DeviceCopy] — only the Device copy of a BOTH recording.
 *  - [DriveCopy]  — only the Drive copy of a BOTH recording.
 */
/**
 * The star at the far right of the card's top row, above the ⋮ button.
 *
 * Tinted explicitly in both states: an un-tinted M3 icon resolves to CoralDeep in this scheme.
 */
@Composable
private fun RowStarButton(isFavourite: Boolean, gold: Color, onToggle: () -> Unit) {
    // Design L: the star is the top-right control of the card, a full-height 44dp button now that
    // the details line no longer has to stay one line tall. Gold when starred.
    IconButton(onClick = onToggle, modifier = Modifier.roundOutlined()) {
        Icon(
            imageVector = if (isFavourite) Icons.Filled.Star else Icons.Filled.StarBorder,
            contentDescription = stringResource(
                if (isFavourite) R.string.playback_unstar else R.string.playback_star
            ),
            tint = if (isFavourite) gold else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp)
        )
    }
}

/**
 * A 44dp round button with a 1dp outline in the theme's outline colour (design L): star, transcript
 * and ⋮ share it. [fill] tints the inside, used for a transcript that is ready.
 */
@Composable
private fun Modifier.roundOutlined(fill: Color = Color.Transparent): Modifier = this
    .size(ROW_ACTION_SIZE)
    .background(fill, CircleShape)
    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
    .clip(CircleShape)

/**
 * The per-row overflow menu: Star, Share, then Delete.
 *
 * Delete costs one more tap than it did as a bare icon. That is the right trade for the only
 * destructive action in the list — and it leaves somewhere to put the next row action without
 * squeezing the name further.
 */
@Composable
private fun RecordingRowMenu(
    onShare: () -> Unit,
    onDelete: () -> Unit,
    /** Null on a row nothing can be merged into it — an import, which was never a call. */
    onMerge: (() -> Unit)? = null,
    onUnMerge: (() -> Unit)? = null,
    onSharePart: () -> Unit = {},
    isFavourite: Boolean = false,
    /** Null leaves Star out of the menu. */
    onToggleFavourite: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.roundOutlined()) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.home_row_menu),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            // First, as on the card: the same action the star under this menu performs.
            if (onToggleFavourite != null) {
                DropdownMenuItem(
                    text = {
                        Text(stringResource(if (isFavourite) R.string.playback_unstar else R.string.playback_star))
                    },
                    leadingIcon = {
                        Icon(if (isFavourite) Icons.Filled.Star else Icons.Filled.StarBorder, contentDescription = null)
                    },
                    onClick = {
                        open = false
                        onToggleFavourite()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_share)) },
                leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                onClick = {
                    open = false
                    onShare()
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.share_clip_menu)) },
                leadingIcon = { Icon(Icons.Filled.ContentCut, contentDescription = null) },
                onClick = {
                    open = false
                    onSharePart()
                }
            )
            if (onMerge != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.merge_menu_action)) },
                    leadingIcon = { Icon(Icons.Filled.CallMerge, contentDescription = null) },
                    onClick = {
                        open = false
                        onMerge()
                    }
                )
            }
            if (onUnMerge != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.merge_menu_take_apart)) },
                    leadingIcon = { Icon(Icons.Filled.CallSplit, contentDescription = null) },
                    onClick = {
                        open = false
                        onUnMerge()
                    }
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.home_delete)) },
                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                onClick = {
                    open = false
                    onDelete()
                }
            )
        }
    }
}

/**
 * Confirms a bulk delete, and asks which copies when the answer is not obvious.
 *
 * The scope question only appears when the selection actually holds a recording kept both on the
 * device and in Drive. Asking every time would put a three-way choice in front of an unambiguous
 * delete; never asking would guess, and guessing here destroys files.
 */
@Composable
private fun BulkDeleteDialog(
    items: List<RecordingItem>,
    needsScopeChoice: Boolean,
    onConfirm: (DeleteScope) -> Unit,
    onDismiss: () -> Unit,
) {
    // Which copies to remove is ONE choice, so it is one field. Laying the three out as buttons —
    // whether beside Cancel or stacked down the dialog — turned a single decision into a wall of
    // actions, and put a destructive option next to the safe one.
    //
    // Defaults to both copies, matching what deleting a single row has always done for a recording
    // held in two places. Nothing is destroyed until Delete is pressed either way.
    var scope by rememberSaveable(stateSaver = DeleteScopeStateSaver) {
        mutableStateOf(DeleteScope.BOTH)
    }

    // Each option carries what it would actually do — "Device only (2 of 3)" — so the consequence
    // is visible while choosing rather than discovered afterwards from a recording that survived.
    val options = listOf(
        DeleteScope.BOTH to R.string.home_bulk_delete_both,
        DeleteScope.DEVICE to R.string.home_bulk_delete_device_only,
        DeleteScope.DRIVE to R.string.home_bulk_delete_drive_only,
    ).map { (s, labelRes) ->
        OptionItem(
            key = s.name,
            label = stringResource(
                R.string.home_bulk_delete_option_count,
                stringResource(labelRes),
                RecordingSelection.affectedCount(items, s),
                items.size,
            ),
        )
    }

    // Which recordings the chosen scope leaves alone, named where there are few enough to name.
    val skipped = RecordingSelection.skipped(items, scope)
    val keptSubject = when {
        skipped.isEmpty() -> null
        skipped.size <= MAX_NAMED_SKIPPED ->
            skipped.joinToString(", ") { RecordingLabel.of(it) ?: it.displayName }
        else -> pluralStringResource(R.plurals.home_bulk_delete_kept_count, skipped.size, skipped.size)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.home_bulk_delete_title, items.size, items.size)) },
        text = {
            Column {
                Text(
                    stringResource(
                        if (needsScopeChoice) R.string.home_bulk_delete_scope_message
                        else R.string.home_bulk_delete_message
                    )
                )
                if (needsScopeChoice) {
                    // No spacer: M3DropdownField carries its own vertical padding, and the two
                    // together left an empty band that made the card taller than its content.
                    M3DropdownField(
                        label = stringResource(R.string.home_bulk_delete_scope_label),
                        selected = options.first { it.key == scope.name },
                        options = options,
                        onOptionSelected = { scope = DeleteScope.valueOf(it.key) },
                    )
                    // Names what survives. A recording the user selected for deletion and did not
                    // get is the one outcome they must never have to discover for themselves.
                    if (keptSubject != null) {
                        Text(
                            text = stringResource(
                                if (scope == DeleteScope.DEVICE) R.string.home_bulk_delete_kept_drive
                                else R.string.home_bulk_delete_kept_device,
                                keptSubject,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
        },
        // Both buttons live in the confirm slot as one centred row. AlertDialog otherwise packs its
        // two slots into the bottom-right corner, which left the actions hanging off one edge of a
        // wide card.
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { onConfirm(scope) }) {
                    Text(stringResource(R.string.home_delete))
                }
            }
        },
    )
}

/** Above this many skipped recordings the dialog says "3 recordings" instead of listing them. */
private const val MAX_NAMED_SKIPPED = 2

private sealed interface DeleteTarget {
    /**
     * Ask which copies, then delete them. The row's own menu always uses this: whether the question
     * is worth asking depends on where the recording lives, and that is the dialog's judgement.
     */
    data object Ask : DeleteTarget
    data object All : DeleteTarget
    data class Single(val uri: Uri) : DeleteTarget
    data class DeviceCopy(val uri: Uri) : DeleteTarget
    data class DriveCopy(val uri: Uri) : DeleteTarget
}

/**
 * Applies a confirmed single delete (G11-A, N2-026) to one recording.
 *
 * Shared by the row's overflow menu and the playback screen so the two cannot drift into deleting
 * different files from the same answer to the same question. A one-copy row never takes the
 * delete-every-same-named-copy path (a stale catalogue could hide a second copy the row never showed),
 * and never deletes a bare URI either (a stale URI reads "missing" and would cascade the data away
 * while the audio survives): like one side of a BOTH row, it is resolved against its pin first, and
 * nothing is deleted when it cannot be found. A BOTH row with "both" keeps the long-standing name walk.
 */
private fun deletePinned(
    action: DeleteAction,
    onDeleteAll: () -> Unit,
    onDeletePinned: (DeleteAction.PinnedCopy) -> Unit,
) {
    when (action) {
        DeleteAction.WholeRecording -> onDeleteAll()
        is DeleteAction.PinnedCopy -> onDeletePinned(action)
        DeleteAction.Nothing -> Unit
    }
}

/**
 * A single recording row: a circular teal disc (play affordance), name/date/number, and size.
 *
 * Behaviour depends on where the recording lives:
 *  - **Single-source** (LOCAL or DRIVE): tapping the row or disc plays its primary [uri] and the
 *    inline teal player (progress slider + elapsed/total + play/pause) is revealed beneath.
 *  - **BOTH**: tapping the row toggles an expanded dropdown listing the Device and Drive copies, each
 *    individually playable via its own teal disc and individually deletable via its own delete icon;
 *    the inline player attaches to whichever copy is playing. A chevron signals expandability.
 *
 * The main-row delete button deletes the whole recording: for single-source rows that is its only
 * copy ([onDeleteUri] on [RecordingItem.uri]); for BOTH rows it deletes every same-named copy
 * ([onDeleteAll]). Per-copy deletion lives inside the BOTH row's expanded sub-entries.
 *
 * @param onDeleteAll Deletes every same-named copy of this recording (delete-both).
 * @param onDeleteUri Deletes a single physical copy at the given Uri.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun RecordingRow(
    onShare: () -> Unit,
    item: RecordingItem,
    playback: RecordingPlaybackController.PlaybackState,
    deleting: Boolean,
    selectionMode: Boolean,
    selected: Boolean,
    onToggleSelected: () -> Unit,
    onPlayUri: (Uri) -> Unit,
    onOpenPlayback: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSeek: (Int) -> Unit,
    onDeleteAll: () -> Unit,
    /** #539: the whole call to the trash (the dialog's "Move to trash"). */
    onTrash: () -> Unit,
    onDeleteUri: (Uri) -> Unit,
    onDeletePinned: (DeleteAction.PinnedCopy) -> Unit,
    transcriptStatus: TranscriptStatus,
    onTranscribe: () -> Unit,
    onOpenTranscript: () -> Unit,
    onRetryTranscript: () -> Unit,
    onMerge: () -> Unit = {},
    /** Opens "Share a part" for this recording. */
    onSharePart: () -> Unit = {},
    /** How many calls this recording was merged from; 0 when it is an ordinary recording. */
    mergedPartCount: Int = 0,
    /** Null unless this recording was made by merging. */
    onUnMerge: (() -> Unit)? = null,
    transcriptPercent: Int = 0,
    /** "Phone call" or the app's name, shown first in the subtitle on the "All calls" list; null elsewhere. */
    originLabel: String? = null,
    /** Why the search line found this row (tag, summary or transcript hit); null when nothing is typed. */
    searchReason: com.baba.callvault.data.transcripts.RecordingSearch.Why? = null,
    /** Whether this recording is starred; see [com.baba.callvault.data.transcripts.FavouriteRepository]. */
    isFavourite: Boolean = false,
    /** Stars or unstars it from the list (paponopap's request, 2026-11-09); null hides the star. */
    onToggleFavourite: (() -> Unit)? = null,
) {
    // The pending delete target drives the confirm dialog: null = closed.
    //
    // Left as a plain remember on purpose, where the screen-level state above is saveable. This is a
    // confirmation for a destructive act, and it holds a Uri for THIS row; a rotation that dismissed
    // it has destroyed nothing, whereas restoring one bound to a row the refreshed list no longer
    // contains would leave a Delete button pointed at something the user can no longer see.
    var deleteTarget by remember { mutableStateOf<DeleteTarget?>(null) }
    var expanded by remember { mutableStateOf(false) }

    val isBoth = item.source == RecordingSource.BOTH

    // Which copies' Uris belong to this row — used to decide whether the row is "active" overall.
    val rowUris = remember(item) { listOfNotNull(item.uri, item.localUri, item.driveUri) }
    val activeUri = playback.activeUri
    val isRowActive = activeUri != null && activeUri in rowUris
    val showsSeekBar = ListPlayback.showsSeekBar(isRowActive, playback.phase)
    // Where a drag on the seek bar would land, so the ring and the time line move with the finger.
    var previewMs by remember { mutableStateOf<Int?>(null) }
    val shownMs = previewMs ?: playback.positionMs

    // Prefer the contact name, then the parsed number, then the raw file name.
    val primaryLabel = RecordingLabel.of(item) ?: item.displayName

    val deleteDialogOpen = deleteTarget != null
    androidx.compose.runtime.DisposableEffect(deleteDialogOpen) {
        if (deleteDialogOpen) HomeDialogGate.rowDialogsOpen++
        onDispose { if (deleteDialogOpen) HomeDialogGate.rowDialogsOpen-- }
    }
    deleteTarget?.let { target ->
        if (target is DeleteTarget.Ask) {
            // #539: the trash first (layout B, or the plain trash confirm, or today's dialog when the trash is off).
            TrashAwareDeleteCopies(
                item = item,
                name = primaryLabel,
                onTrash = {
                    deleteTarget = null
                    onTrash()
                },
                onPermanent = { action ->
                    deleteTarget = null
                    deletePinned(action, onDeleteAll, onDeletePinned)
                },
                onDismiss = { deleteTarget = null }
            )
        } else {
            val message = when (target) {
                is DeleteTarget.DeviceCopy ->
                    stringResource(R.string.home_delete_confirm_device_message, primaryLabel)
                is DeleteTarget.DriveCopy ->
                    stringResource(R.string.home_delete_confirm_drive_message, primaryLabel)
                else -> stringResource(R.string.home_delete_confirm_message, primaryLabel)
            }
            DeleteRecordingDialog(
                name = primaryLabel,
                message = message,
                onConfirm = {
                    deleteTarget = null
                    when (target) {
                        is DeleteTarget.All -> onDeleteAll()
                        is DeleteTarget.Single -> onDeleteUri(target.uri)
                        is DeleteTarget.DeviceCopy -> onDeleteUri(target.uri)
                        is DeleteTarget.DriveCopy -> onDeleteUri(target.uri)
                        DeleteTarget.Ask -> Unit // handled above
                    }
                },
                onDismiss = { deleteTarget = null }
            )
        }
    }

    val cardColor = when {
        // primaryContainer, NOT secondaryContainer: the secondary role in this theme is CoralDeep,
        // so selected rows came out maroon and read as an error or a pending deletion. Selection is
        // neutral, and the brand colour is teal — the same teal as the tick.
        selected -> MaterialTheme.colorScheme.primaryContainer
        // No colour for the playing row: the card looks as it always did; the seek bar under it is
        // what marks it (maintainer's call, 2026-10-26).
        else -> MaterialTheme.colorScheme.surface
    }

    // While selecting, a tap picks the row instead of playing it or expanding its copies — otherwise
    // building a selection would start playback of everything on the way past.
    val onCardClick: () -> Unit = {
        if (selectionMode) onToggleSelected() else onOpenPlayback()
    }

    // Design L (BabApps item 137). Top row: contact photo, name + storage glyphs, labels, star.
    // Bottom row: the play pill, transcript, ⋮. ⋮ sits under the star.
    val context = LocalContext.current
    val palette = rememberCardPalette()
    val number = item.number
    // Cached and off the main thread: ContactPhotos asks the contacts provider at most twice at a
    // time and remembers every answer, and this effect is cancelled when the row scrolls away.
    // Keyed on the contacts version too (C149): when the address book changes, a row looks its contact up again.
    val contactsVersion by ContactsChanges.version.collectAsStateWithLifecycle()
    // A saved contact's recording often carries only the name: its number is then found from the details file or
    // the call log (off the main thread, cached), and the name is used only when no number exists.
    val photoRequest = remember(item.displayName, number, item.contactName, item.localUri, item.startedAtMillis, item.direction) {
        ContactPhotos.Request(
            recordingName = item.displayName,
            number = number,
            contactName = item.contactName,
            recording = com.baba.callvault.ui.common.ContactNumberSources.Recording(
                localUri = item.localUri,
                startedAt = item.startedAtMillis,
                incoming = when (item.direction) {
                    RecordingDirection.INCOMING -> true
                    RecordingDirection.OUTGOING -> false
                    else -> null
                },
                isPhoneCall = com.baba.callvault.data.recordings.RecordingsRepository.isCarrierCall(item.displayName),
            ),
        )
    }
    val contact by produceState<ContactPhotos.Info?>(
        initialValue = ContactPhotos.peek(photoRequest), photoRequest, contactsVersion
    ) {
        value = if (number.isNullOrBlank() && item.contactName.isNullOrBlank()) null else ContactPhotos.load(context, photoRequest)
    }
    val photoTap = RecordingCardLogic.photoTap(
        selectionMode = selectionMode,
        number = number,
        contactKnown = contact?.contactUri != null || item.contactName != null,
        hasContactUri = contact?.contactUri != null
    )
    val photoDescription = when (photoTap) {
        RecordingCardLogic.PhotoTap.OPEN_CONTACT -> stringResource(R.string.row_open_contact, primaryLabel)
        RecordingCardLogic.PhotoTap.ADD_CONTACT -> stringResource(R.string.row_add_contact)
        else -> null
    }
    val phoneLabel = stringResource(R.string.home_call_origin_phone)
    val appLabel = RecordingCardLogic.appLabel(
        origin = com.baba.callvault.data.recordings.CallOrigin.of(item),
        phoneLabel = phoneLabel,
        fallback = originLabel
    )
    val directionMark = RecordingCardLogic.directionMark(item.direction)
    val storage = RecordingCardLogic.storageIcons(item.source)
    val storageLabel = stringResource(
        when (item.source) {
            RecordingSource.LOCAL -> R.string.row_stored_local
            RecordingSource.DRIVE -> R.string.row_stored_drive
            RecordingSource.BOTH -> R.string.row_stored_both
        }
    )
    val errorText = if (isRowActive && playback.phase == RecordingPlaybackController.Phase.ERROR) stringResource(R.string.home_player_error)
        else if (isRowActive && playback.blockedByCall) stringResource(R.string.playback_waits_for_call) else null // a call is on: Play says why (BabApps #536)
    val whenText = buildCardMeta(item, mergedPartCount)
    val discAction = ListPlayback.discAction(isRowActive, playback.phase)
    val durationText = item.durationSeconds?.let { formatDuration(it) }

    CvCard(
        onClick = onCardClick,
        onLongClick = onToggleSelected,
        color = cardColor,
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The photo is its own tap target (opens the contact); the rest of the card opens the
            // recording. The app logo sits on its corner; the direction no longer does.
            Box(modifier = Modifier.size(CARD_PHOTO_SIZE), contentAlignment = Alignment.Center) {
                ContactAvatar(
                    photo = contact?.photo,
                    initial = RecordingCardLogic.initialOf(item.contactName),
                    accent = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(CARD_PHOTO_SIZE)
                        .clip(CircleShape)
                        .then(
                            if (photoTap == RecordingCardLogic.PhotoTap.OPEN_CONTACT ||
                                photoTap == RecordingCardLogic.PhotoTap.ADD_CONTACT
                            ) {
                                Modifier
                                    .clickable { openContactOrAdd(context, contact?.contactUri, number) }
                                    .semantics { contentDescription = photoDescription.orEmpty() }
                            } else Modifier
                        )
                )
                if (RecordingCardLogic.showsLogoBadge(item.voipApp)) {
                    AppLogoBadge(item.voipApp.orEmpty())
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = primaryLabel,
                        style = MaterialTheme.typography.titleMedium,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // fill = false so the title is what ellipsises and the badges keep their
                        // width. An import has no number, direction or contact, so without its badge
                        // it reads as a call whose details all failed to parse — and it differs: no
                        // Drive copy, no retention, no eviction; this phone holds the only copy.
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (item.isImported) {
                        Spacer(Modifier.width(8.dp))
                        ImportedBadge()
                    }
                    if (storage.any) {
                        Spacer(Modifier.width(6.dp))
                        StorageGlyphs(storage, storageLabel, palette)
                    }
                }
                Spacer(Modifier.height(2.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    // Tinted pills (design L): the colour's light tint behind coloured text.
                    if (appLabel != null) {
                        val appTint = palette.appColor(RecordingCardLogic.appTone(appLabel))
                        // Never ellipsized: it is short, and cutting the app's name defeats the label.
                        Text(
                            text = appLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = appTint,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .background(appTint.copy(alpha = 0.14f), CircleShape)
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    if (directionMark != null) {
                        val isIn = directionMark == RecordingCardLogic.DirectionMark.IN
                        val tint = if (isIn) palette.directionIn else palette.directionOut
                        Row(
                            modifier = Modifier
                                .background(tint.copy(alpha = 0.14f), CircleShape)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (isIn) Icons.AutoMirrored.Filled.CallReceived
                                              else Icons.AutoMirrored.Filled.CallMade,
                                contentDescription = null,
                                tint = tint,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            Text(
                                text = stringResource(if (isIn) R.string.row_direction_in else R.string.row_direction_out),
                                style = MaterialTheme.typography.labelMedium,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = tint,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    // A file that will not play replaces the time, since there is no seek bar then to
                    // show anything happened. Never truncated: if the row is too narrow (huge font
                    // scale) the FlowRow moves the time to a second line instead.
                    Text(
                        text = errorText ?: whenText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (errorText != null) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                WaitingAnswerLabel(item.displayName)
                if (searchReason != null) {
                    Spacer(Modifier.height(4.dp))
                    SearchReasonLine(searchReason)
                }
            }
            Spacer(Modifier.width(4.dp))
            // The star's slot also carries the selection tick and the delete spinner, so the column
            // never shifts when a mode changes.
            Box(modifier = Modifier.size(ROW_ACTION_SIZE), contentAlignment = Alignment.Center) {
                when {
                    selectionMode -> Icon(
                        imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary
                               else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                    deleting -> CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    onToggleFavourite != null ->
                        RowStarButton(isFavourite = isFavourite, gold = palette.gold, onToggle = onToggleFavourite)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Plays in the row (a second tap pauses). The rest of the card still opens the page.
            PlayPill(
                isActive = isRowActive,
                playback = playback,
                durationText = durationText,
                enabled = !selectionMode,
                onClick = {
                    when (discAction) {
                        ListPlayback.DiscAction.PLAY -> onPlayUri(item.uri)
                        ListPlayback.DiscAction.PAUSE -> onPause()
                        ListPlayback.DiscAction.RESUME -> onResume()
                        ListPlayback.DiscAction.NONE -> Unit
                    }
                },
                modifier = Modifier.weight(1f)
            )
            if (!selectionMode && !deleting) {
                // One slot, four meanings: transcribe, in progress, read, retry.
                Spacer(Modifier.width(8.dp))
                TranscriptActionButton(
                    status = transcriptStatus,
                    onTranscribe = onTranscribe,
                    onOpen = onOpenTranscript,
                    onRetry = onRetryTranscript,
                    // Ready transcript: the tinted fill.
                    modifier = Modifier.roundOutlined(
                        if (transcriptStatus == TranscriptStatus.DONE)
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        else Color.Transparent
                    ),
                    percent = transcriptPercent
                )
                Spacer(Modifier.width(8.dp))
                RecordingRowMenu(
                    // Share the device copy when there is one: it needs no network to read, and for a
                    // BOTH row the two copies are the same audio.
                    onShare = onShare,
                    onDelete = {
                        deleteTarget = DeleteTarget.Ask
                    },
                    // Merging joins a dropped call to the redial and deletes the parts. An import is
                    // neither half of that, so it is not offered the action at all.
                    onMerge = onMerge.takeIf { MergeCandidates.canMerge(item) },
                    onUnMerge = onUnMerge,
                    onSharePart = onSharePart,
                    isFavourite = isFavourite,
                    onToggleFavourite = onToggleFavourite,
                )
            } else {
                Spacer(Modifier.width(ROW_ACTION_SIZE * 2 + 16.dp))
            }
        }

        if (showsSeekBar) {
            val spokenMs = rememberSpokenPositionMs(playback.positionMs)
            val positionText = stringResource(
                R.string.home_player_position_of,
                formatClock(spokenMs),
                formatClock(playback.durationMs)
            )
            // Elapsed, the bar, the length: the only thing the playing card adds.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = formatClock(shownMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ListSeekBar(
                    positionMs = playback.positionMs,
                    durationMs = playback.durationMs,
                    label = stringResource(R.string.home_player_seek),
                    stateText = positionText,
                    onSeek = onSeek,
                    onPreview = { previewMs = it },
                    formatTime = ::formatClock,
                    // The touch strip is taller than the space it takes: it overhangs into the gap
                    // above and the card's bottom padding, so the card grows by the bar, not the strip.
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 10.dp)
                        .layout { measurable, constraints ->
                            val strip = measurable.measure(constraints)
                            val taken = SEEK_BAR_SPACE.roundToPx()
                            layout(strip.width, taken) { strip.place(0, (taken - strip.height) / 2) }
                        }
                )
                Text(
                    text = formatClock(playback.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Kept, not deleted, and deliberately unreachable: playback belongs on the recording's own
        // screen now, and two players sharing one MediaPlayer was two things to keep in step. Flip
        // INLINE_PLAYER_ENABLED to bring it back.
        if (INLINE_PLAYER_ENABLED && !isBoth && isRowActive) {
            Spacer(Modifier.height(12.dp))
            InlinePlayer(
                playback = playback,
                onPlay = { onPlayUri(item.uri) },
                onPause = onPause,
                onResume = onResume,
                onSeek = onSeek
            )
        }

        // Same: the card no longer expands, so this is unreachable while INLINE_PLAYER_ENABLED is off.
        if (INLINE_PLAYER_ENABLED && isBoth && expanded) {
            Spacer(Modifier.height(12.dp))
            item.localUri?.let { uri ->
                CopySubEntry(
                    source = RecordingSource.LOCAL,
                    label = stringResource(R.string.home_copy_device),
                    sizeBytes = item.localSizeBytes,
                    uri = uri,
                    isActive = activeUri == uri,
                    playback = playback,
                    onPlayUri = onPlayUri,
                    onPause = onPause,
                    onResume = onResume,
                    onSeek = onSeek,
                    deleteContentDescription = stringResource(R.string.home_delete_copy_device_content_desc),
                    onDelete = { deleteTarget = DeleteTarget.DeviceCopy(uri) }
                )
            }
            if (item.localUri != null && item.driveUri != null) Spacer(Modifier.height(8.dp))
            item.driveUri?.let { uri ->
                CopySubEntry(
                    source = RecordingSource.DRIVE,
                    label = stringResource(R.string.home_copy_drive),
                    sizeBytes = item.driveSizeBytes,
                    uri = uri,
                    isActive = activeUri == uri,
                    playback = playback,
                    onPlayUri = onPlayUri,
                    onPause = onPause,
                    onResume = onResume,
                    onSeek = onSeek,
                    deleteContentDescription = stringResource(R.string.home_delete_copy_drive_content_desc),
                    onDelete = { deleteTarget = DeleteTarget.DriveCopy(uri) }
                )
            }
        }
    }
}

/**
 * One sub-entry inside a BOTH row's expanded section, representing a single physical copy (Device or
 * Drive). Tapping its teal disc plays THAT copy ([uri]); when it is the active copy the shared inline
 * player (seek bar etc.) is shown beneath it so progress attaches to the copy that is actually playing.
 */
@Composable
private fun CopySubEntry(
    source: RecordingSource,
    label: String,
    sizeBytes: Long?,
    uri: Uri,
    isActive: Boolean,
    playback: RecordingPlaybackController.PlaybackState,
    onPlayUri: (Uri) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSeek: (Int) -> Unit,
    deleteContentDescription: String,
    onDelete: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val containerColor =
        if (isActive) primary.copy(alpha = 0.10f).compositeOver(MaterialTheme.colorScheme.surface)
        else MaterialTheme.colorScheme.surfaceVariant
    val isLoading = isActive && playback.phase == RecordingPlaybackController.Phase.LOADING
    val isPlaying = isActive && playback.phase == RecordingPlaybackController.Phase.PLAYING

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(containerColor)
            .clickable { if (!isActive) onPlayUri(uri) }
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(primary.copy(alpha = if (isActive) 0.22f else 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                when {
                    isLoading -> CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = primary
                    )
                    else -> Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = stringResource(R.string.home_play_recording),
                        tint = primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            // Source glyph to the left of the Device/Drive tag.
            Icon(
                imageVector = if (source == RecordingSource.DRIVE) {
                    Icons.Filled.Cloud
                } else {
                    Icons.Filled.Smartphone
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = formatSize(sizeBytes ?: 0L),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(4.dp))
            // Per-copy delete: removes ONLY this physical copy, leaving the other untouched.
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = deleteContentDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (isActive) {
            Spacer(Modifier.height(10.dp))
            InlinePlayer(
                playback = playback,
                onPlay = { onPlayUri(uri) },
                onPause = onPause,
                onResume = onResume,
                onSeek = onSeek
            )
        }
    }
}

/** The inline player controls (loading / error / play-pause + teal seek slider + elapsed/total). */
@Composable
private fun InlinePlayer(
    playback: RecordingPlaybackController.PlaybackState,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onSeek: (Int) -> Unit
) {
    when (playback.phase) {
        RecordingPlaybackController.Phase.LOADING -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.home_player_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        RecordingPlaybackController.Phase.ERROR -> {
            Text(
                text = stringResource(R.string.home_player_error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        else -> {
            val isPlaying = playback.phase == RecordingPlaybackController.Phase.PLAYING
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (isPlaying) onPause() else onResume() }) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = stringResource(
                            if (isPlaying) R.string.home_player_pause else R.string.home_player_play
                        ),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = formatMillis(playback.positionMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                SeekBar(
                    positionMs = playback.positionMs,
                    durationMs = playback.durationMs,
                    onSeek = onSeek,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                )
                Text(
                    text = formatMillis(playback.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// -------- Formatting helpers

/** Play disc (48dp) plus its gap (14dp), so the meta line starts under the name rather than the disc. */
/**
 * The two row actions sit at 40dp rather than the default 48dp.
 *
 * A default IconButton centres a 24dp icon in a 48dp box, so two of them side by side put 24dp of
 * dead space between the glyphs — width the contact name did not have. At 40dp they read as a pair
 * and the name gains about 20dp with them, on a row where five characters was the whole budget.
 *
 * Not smaller: 40dp is already under Android's 48dp guidance for a touch target, and these are the
 * two controls on the row that are actually tapped.
 */
/**
 * Whether a recording plays inside its row.
 *
 * Off: tapping a recording opens its own screen, which has the waveform, the skip controls and the
 * speed the strip had no room for. The strip's code stays because it is a working player and the
 * decision is a layout one — but two players over a single MediaPlayer is two things to keep in step,
 * so only one of them is live.
 */
private const val INLINE_PLAYER_ENABLED = false

private val ROW_ACTION_SIZE = 44.dp

/** The contact photo on the card (design L). */
private val CARD_PHOTO_SIZE = 48.dp

/** The storage glyphs after the name. */
private val BADGE_GLYPH_SIZE = 15.dp

/** The height the playing row's seek bar adds to its card; its touch strip overhangs this. */
private val SEEK_BAR_SPACE = 18.dp



/**
 * The muted line under the name: when the call happened, how long it ran, how big the file is.
 *
 * It used to carry a raw "yyyy-MM-dd HH:mm" beside the size column, which left it so little width
 * that the date truncated to "2026…" — present, and useless. Size moved onto this line so it spans
 * the row, and the date became short enough to read at a glance.
 *
 * Duration is omitted rather than faked when it cannot be known (see [CallDurationLookup]). The phone
 * number no longer trails this line: it pushed the date and duration — the two things the line exists
 * for — off the end on any row with a contact name, which is most of them.
 */
/**
 * "4 calls · 23:27" for the progress card's detail line.
 *
 * Resolved from resources rather than through `pluralStringResource`, because it is built in a
 * click handler rather than during composition.
 */
private fun mergeDetail(context: android.content.Context, calls: Int, seconds: Long): String =
    context.resources.getQuantityString(
        R.plurals.merge_summary, calls, calls, formatDuration(seconds)
    )

@Composable
private fun buildSubtitle(item: RecordingItem, mergedPartCount: Int = 0): String {
    val parts = buildList {
        formatWhen(item)?.let { add(it) }
        item.durationSeconds?.let { add(formatDuration(it)) }
        // The opt-in SIM label ("Work", "SIM 2"), next to when and how long: it describes the call.
        item.simLabel?.let { add(it) }
        if (item.sizeBytes > 0) add(formatSize(item.sizeBytes))
        // Last, so it reads as a note about the row rather than competing with when and how long.
        // Without it a merged call is indistinguishable from an ordinary one that happens to be
        // long, and the only clue that three other calls are inside it is that they are missing.
        if (mergedPartCount > 1) {
            add(pluralStringResource(R.plurals.merge_row_badge, mergedPartCount, mergedPartCount))
        }
    }
    return if (parts.isEmpty()) item.displayName else parts.joinToString(" · ")
}

/**
 * "Today 14:30", "Yesterday 09:15", or "29/07/26 14:30" for anything older.
 *
 * Relative days are compared on the calendar day, not on elapsed hours: a call at 23:50 is still
 * "Yesterday" at 00:10, which "less than 24 hours ago" would get wrong.
 *
 * **A row whose name carries no date still gets one.** Where nothing could be parsed this falls back
 * to the file's own last-modified time, which is what [RecordingsRepository.dayKey] has always done
 * for the Date *filter* — so until now a recording could be filed under "Jun 11, 2026" by the filter
 * while its own row showed no date at all. One of the two had to be wrong and it was this one.
 */
@Composable
private fun formatWhen(item: RecordingItem): String? {
    val millis = item.startedAtMillis
        // Only where the name said nothing. A name that parsed far enough to show something keeps
        // showing it: displayDate is the recording's own claim about itself, and the file's
        // timestamp is only evidence about the file.
        ?: item.lastModified.takeIf { item.displayDate == null && it > 0L }
        ?: return item.displayDate
    return callTimeLabel(millis)
}

/** The card's short wording: "13:41", "Yesterday 13:41", "14 Nov" (see [RecordingCardLogic.compactWhen]). */
@Composable
private fun formatWhenCompact(item: RecordingItem): String? {
    val millis = item.startedAtMillis
        ?: item.lastModified.takeIf { item.displayDate == null && it > 0L }
        ?: return item.displayDate
    val kind = RecordingCardLogic.dayKind(millis, System.currentTimeMillis())
    val time = android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(java.util.Date(millis))
    val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or
        (if (kind == RecordingCardLogic.DayKind.EARLIER_YEAR) DateUtils.FORMAT_SHOW_YEAR else DateUtils.FORMAT_NO_YEAR)
    return RecordingCardLogic.compactWhen(
        kind = kind,
        time = time,
        yesterday = stringResource(R.string.home_date_yesterday),
        dateText = DateUtils.formatDateTime(LocalContext.current, millis, flags)
    )
}

/** "12:41" for a call under an hour, "1:05:30" beyond it. */
private fun formatDuration(seconds: Long): String = formatCallDuration(seconds)

/** Formats a byte count as a compact human-readable size (e.g. "1.2 MB"). */
private fun formatSize(bytes: Long): String = formatByteSize(bytes)

/** "1:12" for a position, "1:05:30" past the hour — a long call must not read as "65:30". */
private fun formatClock(millis: Int): String = formatDuration((millis / 1000L).coerceAtLeast(0L))

/** Formats a millisecond duration as m:ss. */
private fun formatMillis(millis: Int): String {
    val totalSeconds = (millis / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}

/** An open Share sheet: which calls, which part the page is about, and what a selection is called. */
private data class CallShareRequest(
    val names: List<String>,
    val start: SharePart,
    val subject: String,
    /** Puts the calls a "first N" share left out back into the page's selection (the selection is cleared when Share is tapped). */
    val keepSelected: (Set<String>) -> Unit = {},
)


/** How many per-row dialogs are open (they live in row composables HomeScreen cannot see into). */
internal object HomeDialogGate {
    var rowDialogsOpen by androidx.compose.runtime.mutableIntStateOf(0)
}

/**
 * The words of a text delete's result (G11-A2 §2.3): "Deleted N", what could not be deleted (it stays selected), and, while
 * files beside the recordings are still being brought in line, that they are. Only what is true at publish time.
 */
internal fun textDeleteMessage(context: android.content.Context, result: LibraryTextDeleter.BatchResult): String {
    val res = context.resources
    val parts = buildList {
        if (result.deleted.isNotEmpty()) add(res.getQuantityString(R.plurals.library_text_deleted_result, result.deleted.size, result.deleted.size))
        if (result.failed.isNotEmpty()) add(res.getQuantityString(R.plurals.library_text_not_deleted_result, result.failed.size, result.failed.size))
        if (result.sidecarsPending > 0) add(res.getString(R.string.library_text_sidecars_updating))
        if (result.deleted.isNotEmpty() && driveKeepsDeletedText(context)) add(res.getString(R.string.library_text_drive_keeps_until_sync))
    }
    return parts.joinToString(" ")
}

/** The intent Home's battery card (NEEDED and ADVISED) opens: "allow unrestricted battery use". The 4741 notice's Allow action uses the same one (G08-B, design §3.2). */
internal fun batteryAllowIntent(context: android.content.Context): android.content.Intent =
    com.baba.callvault.services.call.ForegroundStartGuard.bestBatteryIntent(context)

/**
 * #476: with the text file on and Drive on a daily or weekly sync, the copy of the `.md` in Drive keeps the deleted words until the next
 * sync. The design accepts the delay; the user is told. False when any setting cannot be read (nothing is claimed about Drive then).
 */
internal fun driveKeepsDeletedText(context: android.content.Context): Boolean = runCatching {
    val prefs = com.baba.callvault.data.AppPreferences(context)
    prefs.isWriteTranscriptSidecarEnabled() &&
        prefs.getStorageTarget() != com.baba.callvault.data.StorageTarget.LOCAL &&
        prefs.getSyncScheduleMode() != com.baba.callvault.data.SyncScheduleMode.IMMEDIATE
}.getOrDefault(false)

/** What the off-main read of a missing grant found: the phone's own switch to name, and whether an update is known to have removed it. */
private data class GrantCause(val gate: ShellGrantGate.OemGate?, val lostByUpdate: Boolean)

/** #539: the Recordings top bar's ⋮ menu. Holds "Trash"; the place for the next page-level action. */
@Composable
private fun RecordingsOverflowMenu(onOpenTrash: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.home_row_menu),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            TrashMenuItem(onOpen = {
                open = false
                onOpenTrash()
            })
        }
    }
}
