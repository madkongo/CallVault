/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import androidx.activity.compose.BackHandler
import com.baba.callvault.ui.common.SettingsSidebar
import androidx.compose.runtime.CompositionLocalProvider
import com.baba.callvault.ui.screens.HttpOkQuestion
import com.baba.callvault.ui.screens.LocalOpenSettingsGroup
import com.baba.callvault.ui.screens.ModelNeededRequest
import com.baba.callvault.ui.screens.SettingsGroup
import com.baba.callvault.ui.screens.SettingsGroups
import com.baba.callvault.ui.screens.SettingsScope
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.platform.LocalContext
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.onboarding.OnboardingStatus
import com.baba.callvault.ui.navigation.AppScreen
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.ui.common.SetupScreenWithReportLink
import com.baba.callvault.ui.screens.DisclaimerScreen
import com.baba.callvault.ui.screens.FreezeDialogHost
import com.baba.callvault.ui.screens.HomeScreen
import com.baba.callvault.ui.screens.PermissionsScreen
import com.baba.callvault.ui.screens.SettingsScreen
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import com.baba.callvault.ui.screens.TrashUndoSnackbar
import com.baba.callvault.ui.screens.TrashScreen
import com.baba.callvault.ui.screens.LocalOpenTrash
import com.baba.callvault.ui.screens.WizardScreen
import com.baba.callvault.ui.theme.CallVaultTheme
import com.baba.callvault.ui.viewmodels.AppNavigationViewModel
import com.baba.callvault.ui.viewmodels.HomeViewModel
import com.baba.callvault.ui.viewmodels.SettingsViewModel

/**
 * Top-level router composable called from [MainActivity].
 *
 * Decides which of three destinations to display - the one-time disclaimer, the permissions
 * checklist, or the main settings, wraps every destination in the app theme compose.
 *
 * ## State flow
 * - [AppNavigationViewModel] is the "Brain" for routing: it owns [AppNavigationViewModel.onboardingStatus]
 *   and decides which screen is active.
 * - [SettingsViewModel] is the "Brain" for settings: it owns [SettingsViewModel.updateTrigger]
 *   and all user-preference persistence.
 * - Both expose `StateFlow`s observed via [collectAsState] - the "bridge" that watches a data
 *   stream and triggers a refresh (recompose) whenever a value changes.
 * - [LocalLifecycleOwner] is the object that tells this composable whether the current screen
 *   is visible, in the background, or being destroyed. We attach a [LifecycleEventObserver]
 *   via [DisposableEffect] to refresh state whenever the user returns to the app (e.g. after
 *   granting a permission in the system Settings app).
 */
@Composable
fun AppNavigationScreen(
    notificationDestination: NotificationDestination = NotificationDestination.None,
    onNotificationDestinationHandled: () -> Unit = {},
    openRecording: String? = null,
    onOpenRecordingHandled: () -> Unit = {},
    openTranscript: String? = null,
    onOpenTranscriptHandled: () -> Unit = {}
) {

    val activityContext = LocalContext.current

    /** [LocalLifecycleOwner] provides the lifecycle of the current screen (Activity/Fragment).
     *  We observe it so we know when the user navigates back to the app. */
    val lifecycleOwner = LocalLifecycleOwner.current

    // AppNavigationViewModel - the "Brain" for routing: owns onboarding state.
    val appNavViewModel: AppNavigationViewModel = viewModel()

    // SettingsViewModel - the "Brain" for settings: owns theme + preference state.
    val settingsViewModel: SettingsViewModel = viewModel()

    /**
     * [collectAsState] bridges the [AppNavigationViewModel.onboardingStatus] `StateFlow` to Compose.
     * Every time the flow emits a new [OnboardingStatus.Status] value, Compose triggers a
     * refresh (recompose) so [resolveScreen] picks the correct destination.
     */
    val onboardingStatus by appNavViewModel.onboardingStatus.collectAsStateWithLifecycle()

    /**
     * [collectAsState] bridges the [AppNavigationViewModel.manualScreen] `StateFlow` to Compose.
     * When non-null (and onboarding has resolved to Home), it overrides the resolved screen so the
     * user can step into Settings — there is no Jetpack NavHost, so this is the manual nav mechanism.
     */
    val manualScreen by appNavViewModel.manualScreen.collectAsStateWithLifecycle()

    /**
     * [collectAsState] bridges the [SettingsViewModel.updateTrigger] `StateFlow` to Compose.
     * Reading allow us to trigger a refresh (recompose) whenever the user changes a setting that requires a
     * major UI update (e.g. theme change) that can only be updated here in the AppNavigationScreen.
     */
    val settingsViewModelUpdateTrigger by settingsViewModel.updateTrigger.collectAsStateWithLifecycle() // reading .value here is required so it trigger a recomposition as soon as it changes.

    // AppPreferences is used to read preferences directly.
    val preferences = settingsViewModel.preferences

    // Listen for refresh in the SettingsViewModel, as certain settings changes may change some checks in the onboarding status.
    LaunchedEffect(settingsViewModelUpdateTrigger) {
        val newStatus = OnboardingStatus.getStatus(activityContext, preferences)
        if (newStatus != onboardingStatus) {
            appNavViewModel.refresh()
        }
    }

    // resolveScreen reads the flow-backed onboardingStatus - no direct preference reads here,
    // which is what caused the stale-state bug that existed before this architecture.
    val resolvedScreen = resolveScreen(onboardingStatus)

    // The manual override (e.g. Settings) is only honoured once onboarding has fully resolved to Home.
    // If onboarding state regresses (e.g. a permission is revoked), the override is ignored so the
    // router pulls the user back into the correct onboarding step.
    val screenState = if (resolvedScreen == AppScreen.Home && manualScreen != null) manualScreen!! else resolvedScreen

    // [DisposableEffect] attaches a [LifecycleEventObserver] to [lifecycleOwner].
    // When the user returns to the app (ON_RESUME), both ViewModels refresh so the screen
    // reflects any changes made while the app was in the background (e.g. permission granted).
    // [onDispose] removes the observer to prevent leaks when this composable leaves the tree.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                appNavViewModel.refresh()
                settingsViewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // ---- Which section of Home is showing.
    //
    // Read once per visit rather than on every recomposition: this is a SharedPreferences read, and
    // the answer cannot change underneath us — only [goToSection] writes it, and it updates the state
    // below in the same breath.
    //
    // What opens is the start page the user chose in Settings (BabApps item 133), the hub unless
    // they picked another. The last section used is still written, but no longer decides this.
    val storedSectionKey = remember { preferences.getStartPageKey() }

    // Null until the user (or a notification) has actually navigated. Until then the section is
    // derived from what was stored, every composition, which is what makes "reopen where you were"
    // land without a frame of the hub first: an effect that resolved it after the first composition
    // would show the hub and then swap.
    var chosenSection by rememberSaveable { mutableStateOf<HomeSection?>(null) }
    val section = chosenSection ?: HomeSection.opening(resolvedScreen, storedSectionKey) ?: HomeSection.Hub

    // Every navigation between sections goes through here, so persisting it cannot be forgotten in
    // one of the places that navigates.
    val goToSection: (HomeSection) -> Unit = { next ->
        chosenSection = next
        preferences.setLastHomeSection(next)
    }

    // A notification tap says what it was about, and now it decides where it lands: all four go to
    // the hub, because the status card, the update offer and the banners are all there. Without
    // this, "recording is broken" could open onto a transcript list with no sign of the problem —
    // silently, since nothing crashes.
    //
    // Acknowledged whatever the router decided, including when it decided onboarding: a notification
    // cannot jump ahead of the disclaimer or the wizard, and a request that outlives the visit it
    // arrived in would re-navigate later, out of nowhere. Logged because "which notification did you
    // tap?" is a question a debug report otherwise cannot answer.
    LaunchedEffect(notificationDestination, screenState) {
        if (notificationDestination == NotificationDestination.None) return@LaunchedEffect
        val target = HomeSection.forNotification(resolvedScreen, notificationDestination)
        if (target != null) goToSection(target)
        // The http OK notice (W3-G13 §16.5): Settings opens at the custom server, below.
        if (target != null && notificationDestination == NotificationDestination.HttpOk) HttpOkQuestion.request()
        // The model notice (BabApps #576): Settings opens at the transcription group, where the model is got.
        if (target != null && notificationDestination == NotificationDestination.ModelNeeded) ModelNeededRequest.request()
        AppLogger.d(
            "CV:Nav",
            "Opened from the ${notificationDestination.key} notification; showing $screenState" +
                (target?.let { ", section ${it.key}" } ?: "")
        )
        onNotificationDestinationHandled()
    }

    // A request to land on one recording cannot outlive the visit it arrived in, for the same
    // reason a notification's cannot: held unacknowledged, it would fire whenever onboarding
    // finally resolved to Home, which could be days and several screens later. Home acknowledges it
    // itself once it has somewhere to put it; here we only drop the ones Home will never see.
    LaunchedEffect(openRecording, screenState) {
        if (openRecording == null || screenState == AppScreen.Home) return@LaunchedEffect
        AppLogger.d("CV:Nav", "Asked to open a recording during $screenState; dropping the request")
        onOpenRecordingHandled()
    }

    // The same guard for a transcript asked for by name, and for the same reason: a request held
    // unacknowledged would fire whenever onboarding finally resolved to Home, which could be days
    // and several screens later. Home acknowledges it itself once it has somewhere to put it.
    LaunchedEffect(openTranscript, screenState) {
        if (openTranscript == null || screenState == AppScreen.Home) return@LaunchedEffect
        AppLogger.d("CV:Nav", "Asked to open a transcript during $screenState; dropping the request")
        onOpenTranscriptHandled()
    }

    // Derive the active theme from AppPreferences so a theme change triggers a refresh (recompose)
    // and is applied immediately.
    val darkTheme = when ( preferences.getThemeMode()) {
        AppPreferences.ThemeMode.LIGHT -> false
        AppPreferences.ThemeMode.DARK   -> true
        AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val dynamicColor = preferences.isDynamicColorEnabled()

    // -------- Show the right screen
    CallVaultTheme(darkTheme = darkTheme, dynamicColor = dynamicColor) {
        when (screenState) {

            // Every setup screen carries the pinned "Send a report" link, so a setup that never finishes
            // can still be reported (BabApps item 92: a tester stuck at pairing could not reach Settings).
            AppScreen.Disclaimer -> SetupScreenWithReportLink("Disclaimer") {
                DisclaimerScreen(
                    onContinue = {
                        preferences.setDisclaimerAccepted(true)
                        appNavViewModel.refresh()
                    }
                )
            }

            AppScreen.Permissions -> SetupScreenWithReportLink("Permissions") {
                PermissionsScreen(
                    status              = onboardingStatus,
                    onPermissionGranted = { appNavViewModel.refresh() },
                    // Opened from Home, the repair form can be left (back, or Done); put there by the router (the pairing is lost), it cannot.
                    onLeaveRepair       = if (manualScreen == AppScreen.Permissions) ({ appNavViewModel.navigateBack() }) else null,
                )
            }

            AppScreen.Wizard -> SetupScreenWithReportLink("Wizard") {
                WizardScreen(
                    // The wizard persists everything + flips the wizardCompleted flag on Finish; refreshing
                    // the onboarding status here advances the router from Wizard to Home.
                    onFinished = { appNavViewModel.refresh() }
                )
            }

            // Settings is a PANEL over Home, not a destination: Home stays composed underneath, so
            // closing is instant and nothing behind is rebuilt. SettingsSidebar owns back, the scrim
            // tap and the swipe; the gear only has to open it.
            AppScreen.Home -> {
                // Whether the Settings page is showing. It is a full page over Home (BabApps item 135).
                var settingsOpen by rememberSaveable { mutableStateOf(false) }
                // #539: whether the Trash screen is showing. Like Settings, a page OVER Home, not a destination: Home stays composed,
                // so its lifecycle observer, its saved state (selection, open recording) and the Settings page under it all survive.
                var trashOpen by rememberSaveable { mutableStateOf(false) }

                // Held here rather than defaulted inside HomeScreen so the resume observer below and
                // the list are demonstrably the same instance. `viewModel()` resolves against the
                // Activity's store, so this is the instance HomeScreen would have built anyway.
                val homeViewModel: HomeViewModel = viewModel()

                // Returning to the app re-runs HomeViewModel.refresh(), and this is the level it has
                // to happen at. refresh() is not a list reload: it recomputes the status card, runs
                // the setup-health sweep and silently re-grants WRITE_SECURE_SETTINGS when an
                // install-over has dropped it — a grant whose absence has already cost a real
                // 13-minute call. Owned by the recordings screen, all of that ran only while the
                // recordings list was what you resumed onto; owned here, it runs whatever section is
                // showing. HomeScreen no longer registers one, so there is still exactly one.
                //
                // Deliberately inside the Home branch and not beside the router's own observer
                // above: during onboarding there is no recorder, no folder and nothing to heal, and
                // building HomeViewModel there would start a full recordings pass behind the wizard.
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_START) homeViewModel.setUiVisible(true)
                        if (event == Lifecycle.Event.ON_STOP) homeViewModel.setUiVisible(false)
                        if (event == Lifecycle.Event.ON_RESUME) {
                            homeViewModel.onHomeVisible()
                            homeViewModel.refresh()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                // Back from Settings or another section: Home is in view again, so a stale folder answer is
                // looked at (a preference read when it is fresh). OnePlus 9 Pro, 2026-11-20.
                LaunchedEffect(settingsOpen, trashOpen, section) { if (!settingsOpen && !trashOpen) homeViewModel.onHomeVisible() }

                // Back from a section returns to the hub. From the hub, nothing is registered at all
                // and the gesture leaves the app — swallowing it there would make CallVault the one
                // app on the phone you cannot back out of.
                //
                // Registered here, above the panel and above Home, so it is the LAST resort:
                // Compose hands back to the most recently composed enabled handler, and the drawer's
                // (open), selection mode's and the open recording's are all composed below this one.
                // Deliberately inside the Home branch — during onboarding there are no sections, and
                // a handler registered out there would swallow back on the wizard.
                BackHandler(enabled = section != HomeSection.Hub) { goToSection(HomeSection.Hub) }

                // Which page's settings the panel shows. Taken from the section showing when the gear is
                // tapped, so each page's settings icon opens its own scope and the hub opens everything,
                // without the pages themselves knowing about it. Only the new Settings screen uses it.
                var settingsScope by rememberSaveable { mutableStateOf(SettingsScope.ALL) }

                // A shortcut asked for one group ("No speech model yet", the summary card): the key of the
                // group to open and scroll to, cleared once Settings has done it.
                var settingsGroupRequest by rememberSaveable { mutableStateOf<String?>(null) }
                val openSettingsGroup: (SettingsGroup) -> Unit = { group ->
                    settingsScope = SettingsGroups.pageOf(group)
                    settingsGroupRequest = group.key
                    settingsOpen = true
                }

                // The http OK notice asked for the custom server's question: Settings opens at its group (general r1 M1).
                val httpOkWanted by HttpOkQuestion.wanted.collectAsStateWithLifecycle()
                LaunchedEffect(httpOkWanted) { if (httpOkWanted) openSettingsGroup(SettingsGroup.TRANSCRIPTION_AND_SUMMARIES) }
                val modelNeededWanted by ModelNeededRequest.wanted.collectAsStateWithLifecycle()
                LaunchedEffect(modelNeededWanted) {
                    if (modelNeededWanted && ModelNeededRequest.take()) openSettingsGroup(SettingsGroup.TRANSCRIPTION_AND_SUMMARIES)
                }

                // A tap on Share, Transcribe, Summarise or Join while the backups are paused opens the Home card's question here (G09-A F2).
                val homeState by homeViewModel.uiState.collectAsStateWithLifecycle()
                FreezeDialogHost(recordings = homeState.recordings, onDelete = homeViewModel::deleteRecording)

                val openTrash: () -> Unit = { trashOpen = true }
                CompositionLocalProvider(LocalOpenSettingsGroup provides openSettingsGroup, LocalOpenTrash provides openTrash) {
                Box(Modifier.fillMaxSize()) {
                // Under the Trash page, Home and Settings are hidden from TalkBack (they are covered, not gone).
                Box(if (trashOpen) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) {
                SettingsSidebar(
                    open = settingsOpen,
                    onClose = { settingsOpen = false },
                    settings = {
                        SettingsScreen(
                            viewModel = settingsViewModel,
                            onBack = { settingsOpen = false },
                            settingsScope = settingsScope,
                            onScopeChange = { settingsScope = it },
                            openGroupRequest = SettingsGroup.fromKey(settingsGroupRequest),
                            onOpenGroupHandled = { settingsGroupRequest = null },
                        )
                    },
                ) {
                    HomeScreen(
                        section = section,
                        isCoveredBySettings = settingsOpen || trashOpen,
                        onSelectSection = goToSection,
                        onOpenRepairForm = { appNavViewModel.navigateTo(AppScreen.Permissions) },
                        onOpenSettings = {
                            settingsScope = SettingsGroups.scopeFor(section)
                            settingsOpen = true
                        },
                        openRecording = openRecording,
                        onOpenRecordingHandled = onOpenRecordingHandled,
                        openTranscript = openTranscript,
                        onOpenTranscriptHandled = onOpenTranscriptHandled,
                        onOpenTrash = openTrash,
                        viewModel = homeViewModel
                    )
                }
                }
                // #539: "Moved to trash · Undo" after a trash from Home, over whichever section is showing.
                if (!settingsOpen && !trashOpen) TrashUndoSnackbar(homeViewModel, Modifier.align(Alignment.BottomCenter))
                // #539: the Trash page over everything; back returns to what it was opened from (Home, or Settings).
                // A Surface: it draws the background and takes every touch, so nothing underneath can be tapped through it.
                if (trashOpen) Surface(Modifier.fillMaxSize()) { TrashScreen(onBack = { trashOpen = false }) }
                }
                }
            }

            // Kept so an in-flight manual navigation (or a restored state that still names Settings)
            // resolves to something rather than falling through the `when`. It is no longer reachable
            // from the UI — nothing calls navigateTo(Settings) — and comes out once the panel has run
            // on a device.
            AppScreen.Settings -> {
                BackHandler { appNavViewModel.navigateBack() }
                SettingsScreen(
                    viewModel = settingsViewModel,
                    onBack = { appNavViewModel.navigateBack() }
                )
            }
        }
    }
}

// -------- Private helpers

/**
 * Maps an [OnboardingStatus.Status] snapshot to the [AppScreen] that should be visible.
 *
 * The logic is intentionally linear:
 *  1. Disclaimer first — the user must accept before anything else is shown.
 *  2. Permissions next — every permission granted (first setup), or the transport paired (after setup: the repair form).
 *  3. Wizard next — the one-time setup wizard must be completed.
 *  4. Home last — the default landing screen. After setup a revoked permission never locks the user out of it (N2-075).
 *
 * Settings is intentionally NOT produced here; it is reached only via manual navigation
 * (see [AppNavigationViewModel.navigateTo]).
 *
 * Relying on [OnboardingStatus.Status] (part of the `StateFlow`) instead of reading preferences
 * directly ensures that each acceptance/grant emits a new value through the flow, which
 * triggers a refresh (recompose) in [AppNavigationScreen] and advances the user automatically.
 *
 * @param status The latest snapshot emitted by [AppNavigationViewModel.onboardingStatus].
 * @return The [AppScreen] that matches the user's current setup progress.
 */
internal fun resolveScreen(status: OnboardingStatus.Status): AppScreen {
    return when (status.route()) {
        OnboardingStatus.Route.DISCLAIMER -> AppScreen.Disclaimer
        OnboardingStatus.Route.PERMISSIONS -> AppScreen.Permissions
        OnboardingStatus.Route.WIZARD -> AppScreen.Wizard
        OnboardingStatus.Route.HOME -> AppScreen.Home
    }
}
