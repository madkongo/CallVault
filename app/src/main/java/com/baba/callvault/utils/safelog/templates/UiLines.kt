/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class UiLines(override val text: String) : LogTemplate {
    OVERLAY_NO_DISPATCHER("after-call overlay: no back dispatcher"),
    OVERLAY_BACK_REFUSED("after-call overlay: back callback refused ({}); key path only"),
    OVERLAY_BACK_UNREGISTER_FAILED("after-call overlay: back callback unregister failed ({})"),
    TOGGLE_TIMED_OUT("off-wifi toggle: transition timed out; result unknown"),
    TOGGLE_THREW("off-wifi toggle: transition threw ({})"),
    TOGGLE_LATE("off-wifi toggle: a timed-out transition finished late ({}); result ignored"),
    TOGGLE_LATE_THREW("threw {}"),
    TOGGLE_LATE_RESULT("armed={} closed={}"),
    TOGGLE_LATE_UNREAD("unread"),
    NUMBERDATA_RECHECK_FAILED("number data: a cold ignore re-check failed ({}); the call stays recorded"),
    NUMBERDATA_WARM("number data warm: touched={} listed={} cpu={}ms wall={}ms heap~{}KB try={} region={}"),
    NUMBERDATA_GAVE_UP("number data warm failed {} times ({}); app-call ignore checks stay unsure and record; {} re-checks dropped"),
    MODEL_NET_WATCH_NONE("model screen: no connectivity service; the Wi-Fi note updates on resume only"),
    MODEL_NET_WATCH_FAILED("model screen: could not watch the network ({}); the Wi-Fi note updates on resume only"),
    MODEL_NET_UNWATCH_FAILED("model screen: could not stop watching the network ({})"),
    SUMMARY_NAME_RESOLVE_FAILED("summary: the caller name could not be read ({}); the summary says the other person"),
    CLOUD_ERROR_BODY_DEADLINE("cloud error body: not read within its deadline; the connection is closed and the body counts as unread"),
    UNSTAR_TICK_REGISTER_FAILED("unstar dialog: date-change receiver not registered ({}); the day word follows the midnight timer only"),
    UNSTAR_TICK_UNREGISTER_FAILED("unstar dialog: date-change receiver not removed ({})"),
    WORD_NULL("null"),
    HOME_RECORDING_GONE("home: a recording is gone (deleted or renamed outside the app); reconciling the folder"),
    HOME_MIC_TOGGLE_READ_FAILED("home: the microphone toggle read failed ({})"),
    HOME_QUIET_RELOAD_SKIPPED("home: the catalog changed with no UI visible; the list reloads on the next resume (logged once per hidden spell)"),
    HOME_SETUP_SWEEP_FAILED("home: the setup-health sweep failed ({}); claiming nothing"),
    NUMBER_SEARCH_REGION_UNKNOWN("number search: region unknown; trunk prefix assumed 0"),
    HOME_APP_FILTER_CLEARED("home app filter cleared: no recordings"),
    HOME_LISTING_BUILD_FAILED("home: the list could not be built ({}); keeping the last list"),
    VOIP_ICON_LABELS_FAILED("app icons: the installed apps could not be listed ({}); badges show the plain glyph, retrying later"),
    WAVEFORM_PAGE_DRAW_ALREADY_FAILED("waveform: page draw already failed this run"),
    WAVEFORM_BACKGROUND_STEPPED_ASIDE("waveform: a background draw stepped aside for a page the user opened; it tries again later"),
    WAVEFORM_PAGE_QUEUE_FAILED("waveform: the page draw could not be queued ({})"),
    WAVEFORM_PAGE_CANCEL_FAILED("waveform: the page draw could not be cancelled ({})"),
    PLAYBACK_OPEN_TIMED_OUT("playback: open timed out (drive={})"),
    PLAYBACK_OPEN_FAILED("playback: open failed ({})"),
    PLAYBACK_PAUSED_FOCUS_LOST("playback: paused, another sound took the audio focus (change {})"),
    PLAYBACK_PAUSED_NOISY("playback: paused, the audio route is about to become loud"),
    PLAYBACK_FOCUS_REFUSED("playback: not started, the audio focus was refused (a call or another app holds it)"),
    PLAYBACK_NOTICE_CALL_FAILED("playback notice: {} failed ({})"),
    PLAYBACK_NOTICE_START_FAILED("playback notice: the service could not be started ({}); the recording plays without it while the app is open"),
    PLAYBACK_NOTICE_BG_START_REFUSED("playback notice: {} could not bring the service to the foreground; staying paused"),
    PLAYBACK_REFUSED_IN_CALL("playback: not played, the audio mode is {} (a call is on)"),
    PLAYBACK_PAUSED_MODE("playback: paused, the audio mode changed to {}"),
    PLAYBACK_REFUSED_LOCKED("playback: {} refused from outside the app, the app lock is on"),
    PLAYBACK_REFUSED_KEYGUARD("playback: {} refused from outside the app, the phone is locked"),
    PLAYBACK_NOTICE_POSTED("playback notice: posted (notifications allowed: {}, channel off: {})"),
    PLAYBACK_NOTICE_STALE_CLEARED("playback notice: a notice left by a dead process was removed"),
    PLAYBACK_STOPPED_FOR_MERGE("playback: stopped, the recording is being replaced by a merge"),
    PLAYBACK_STOPPED_RECORDING_GONE("playback: stopped, the recording left the library"),
    PLAYBACK_NOTICE_ENDED("playback notice: ended ({})"),
    SHARE_CHOOSER_FAILED("share: chooser failed ({}, n={})"),
    SHARE_OVER_BUDGET("share: the files' addresses do not fit one share ({} files); nothing was sent"),
    LOCK_UNLOCK_STEP("lock screen: {} after unlock {}"),
    LOCK_UNLOCK_STEP_NO_ACTION("lock screen: the unlock step was started with no action it knows; nothing sent"),
    LOCK_UNLOCK_SEND_FAILED("lock screen: {} could not be sent to its service ({}); nothing was changed"),
    LOCK_UNLOCK_NO_KEYGUARD("lock screen: the system could not ask for the unlock for {}; nothing sent"),
    LOCK_FENCE_REFUSED("lock screen: {} refused: the phone reads locked and the tap did not come through the unlock step"),
    LOCK_FENCE_SETTLED("lock screen: {} applied: the phone finished unlocking as the tap arrived"),
    LOCK_TILE_ASKS_UNLOCK("tile: turning recording off asks for the unlock (the lock reads {})"),
    LOCK_TILE_UNCHANGED("tile: switch changed while unlocking; nothing applied"),
    LOCK_TILE_UNLOCK_FAILED("tile: the unlock could not be asked for ({}); nothing applied"),
    ;
    override val area get() = "UI"
}
