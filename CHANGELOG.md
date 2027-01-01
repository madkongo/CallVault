# Changelog

All notable changes to CallVault are documented here. The format is based on
[Keep a Changelog](https://keepachangelog.com/), and this project uses semantic-ish versioning.

## [Unreleased]

### Added
- **TinyASR for on-device transcription.** New installs transcribe with TinyASR: one 31-40 MB model for the chosen language
  instead of a Whisper model of 190-874 MB, and many times faster. Whisper stays under Settings ▸ Transcription ▸ Model, and an
  install that already uses a Whisper model keeps it.
- **"Detect automatically" with TinyASR.** The start of each call decides its language, and that language's model writes it.
  Download each language your calls use; a call in one that is not downloaded fails with its name, rather than being written
  in the wrong language.

## [2.5.3] — 2026-12-28

<!-- The release step sets the date. Everything in 2.5.3 is 🧪 VERIFYING unless a line says otherwise: tested with unit tests,
emulators and the OnePlus 9 Pro; the Samsung Wi-Fi call and app-call echo fixes wait for the people who reported them. -->

### Highlights

The changes on the What's New card.

- **Collections.** Put calls from any app into your own groups, with Starred first. Calls in a collection are kept from auto-delete, like Starred calls, and CallVault asks before a removal would let auto-delete take a call within the next week. (BabApps #690) <!-- 🧪 VERIFYING -->
- **Playback volume.** A volume slider from 0% to 200% on the recording page, and "Even out voices", which brings quiet and loud voices closer together. Kept for each recording; the file itself is not changed. (BabApps #689) <!-- 🧪 VERIFYING; the "Even out voices" wording ✅ VERIFIED 2026-12-21 (owner, OP12) -->
- **Notes on the card.** A call's note shows on its card in the list, can be added or edited from the menu, and is found by the search again. (BabApps #688, #466) <!-- 🧪 VERIFYING -->
- **Samsung Wi-Fi calls that came out silent.** Some Samsung phones run a Wi-Fi call in communication mode from its first second. CallVault now asks Android whether the call runs over Wi-Fi and, if so, switches to the capture it uses for app calls, to try to record both sides. (BabApps #695, #697) <!-- 🧪 VERIFYING: no Samsung here to test on -->
- **App calls that start with an echo.** When the other person's voice comes back through the microphone late, the start of the call was heard twice until CallVault had measured the delay. The start is now corrected after the call. If anything about the correction is in doubt, the recording stays as it was. (BabApps #698) <!-- 🧪 VERIFYING -->
- **A phone call during an app call.** The app call recorded so far is saved when the phone call takes over. (BabApps #693) <!-- 🧪 VERIFYING -->
- **Clicks.** A cause of repeated clicks in calls recorded with "Keep recording if the helper stops" on is fixed; if a phone still produces them, CallVault uses the direct way of recording on the next calls. (BabApps #672) <!-- 🧪 VERIFYING -->
- **Safer clean-up.** Auto-delete removes only files CallVault can prove it made, and Settings says how many it leaves alone. Un-merging carries on if you leave its screen; if the app is closed in the middle, CallVault tells you it was interrupted. No other clean-up touches a call while it is being merged or split. (BabApps #157, #594, #599, #609, #582) <!-- 🧪 VERIFYING -->
- **File names for app calls.** Add `{source}` to a custom file name to show Phone, WhatsApp, Telegram and so on. App calls follow a custom name when it has `{source}` and `{date}`. (BabApps #560) <!-- 🧪 VERIFYING -->
- **Fewer notices.** The switch for the messages shown over the call screen is now called "Pop-up notifications over the call screen", explains itself, sits under Settings ▸ Recording and is found by searching for "notification". "Saving…" has its own notification category, "Saving recordings", so it can be switched off in Android's settings. (BabApps #707, #564) <!-- Settings part of #707 ✅ TESTED BY CLAUDE 2026-12-27 on the OnePlus 9 Pro; the rest 🧪 VERIFYING -->

### Fixed
- **Repeated crashes with no speech model.** Automatic transcription with no model installed ran again about every second and could crash the app. It now waits for a model and says so. (BabApps #576, #597, #612)
- **Speaker names with Groq.** Transcripts made by Groq keep the speaker names. (BabApps #677)
- **Updates.** An update download survives a lost Wi-Fi connection instead of ending in a broken file. (BabApps #563)
- **With "Keep recording if the helper stops" on, a recording that stopped after an audio change,** for example when leaving Android Auto: a refused takeover is tried once more, and the end is reported for what it was. (BabApps #674)
- **App calls whose microphone the phone had already silenced** wait for the call's own microphone instead of stopping at 0:00. (BabApps #673)
- **A microphone stream that dies during a call** is opened again, and the time it was down is written as silence, so the two sides stay in step. (BabApps #569, #571)
- **Plain http transcription servers.** "Always allow for this server" remembers your answer; Forget takes it back. (BabApps #640)
- **Date and time** show on every row of the recordings list, not only on recent calls. (BabApps #651)
- **"Call in progress" notice** goes away when the call ends, also with the Ready notification switched off. (BabApps #692)
- **App calls are no longer named after another app's notice,** such as "displaying over other apps". (BabApps #696)
- **Off-Wi-Fi recording that stops at every Wi-Fi drop:** CallVault recognises the USB setting that causes it and says what to change. (BabApps #681)
- **Contact names** lose the characters a file name can't carry. (BabApps #572)
- **Imported audio** is shown as saved when no transcription model is installed. (BabApps #661)
- **Merged and split calls** show the right length to the second. (BabApps #662)
- **Other accessibility services** are left as they were during app calls. (BabApps #574)
- **Apps you switched off for app-call recording** are respected on phones that report the calling app differently. (BabApps #675)
- **Less work during app calls:** the check for voice chats reads far less from Android. (BabApps #579, #590, #325)

### Changed
- **Your tags are now collections.** Every call that already has a tag is kept from auto-delete and from the space limit, like a Starred call. (BabApps #690) <!-- 🧪 VERIFYING -->
- **Merge and un-merge keep what you started from.** The new recording is made and checked, and the old ones stay until you move them to the trash. The "keep originals" switch is gone. (BabApps #582) <!-- 🧪 VERIFYING -->
- **Auto-delete leaves older files it can't prove are CallVault's.** After updating, some recordings it used to delete may stay, and they don't count toward the space limit. Delete them yourself in the list if you don't want them. (BabApps #157) <!-- 🧪 VERIFYING -->
- **Notes** stop at 500 characters; longer ones you already have are kept. (BabApps #688)
- **Reports say more.** A debug report says why a call was not recorded or why it stopped, what removed a recording, and what the Wi-Fi call check read. Error text in shared reports is redacted more strictly. (BabApps #701, #685, #679, #521)

## [2.5.2] — 2026-12-11

Published as **2.5.2.1** (20961), so that people on the private 2.5.2 builds are offered the update; the app is the same as build 20960.

<!-- The release step sets the date. Everything in 2.5.2 is 🧪 VERIFYING: almost every review batch since 2026-11-26 was
tested on emulators only; the OP9 pass and the real calls are batched for the end (OWNER-ASKS A3, A5). -->

### Latest additions and fixes
- **Contact photos now show on recording cards.** Recordings named by the contact alone had no number, so their photo was never looked up; the card now finds the number from the call details or the call log. <!-- ✅ VERIFIED 2026-12-10 (owner, OP12) -->
- **Deleting a recording you already removed in a file manager works again.** It no longer says "the device copy could not be reached"; a folder CallVault can't open now offers "Choose folder". (BabApps #557) <!-- ✅ VERIFIED 2026-12-10 (owner, OP12) -->
- **"Your phone has closed CallVault" tells the real cause.** After "Clear all" in recent apps it says so and asks you to lock CallVault there, gives no battery advice when the battery is already unrestricted, and ignores closes from before the update. (BabApps #558) <!-- ✅ VERIFIED 2026-12-10 (owner, OP12) -->

- **Calls are recorded even when CallVault was closed.** If the phone (or "Clear all", or a force stop) closes CallVault, the recorder now notices calls itself, records them, and hands them to CallVault when it comes back, checked against your recording settings. On by default; Settings → Recording can turn it off. (BabApps #558, reporter 001) <!-- ✅ VERIFIED 2026-12-10 (owner, OP12: carrier call with CallVault closed, recorded and adopted, listened) -->
- **App calls record again on phones that refuse an append-mode file.** On Samsung's December update (and on the OP12 for the new recorder files), handing the recorder the AAC recovery file failed, so every WhatsApp/Telegram call was lost without a warning. The file is now opened normally; a start that still fails is retried once without it, logged as a transport failure (not "refused"), and the user is warned. (BabApps #561, a tester) <!-- 🧪 VERIFYING: OP12 WhatsApp call in AAC recorded first try (owner 2026-12-10); waits for the Samsung reporter -->

- **Trash bin.** Deleting a recording or a transcript can now move it to the trash instead of deleting it for good: Undo right away, or restore it from Settings → Trash within the keep time (30 days by default, adjustable or off). "Empty trash" deletes for good, and the trash is emptied early when the phone runs out of space. The Drive copy is deleted only when the trash is emptied. (BabApps #539) <!-- ✅ VERIFIED 2026-12-11 (owner, OP12, 20960): after-call notification Delete went straight to the trash, Restore brought it back; on a second real call, Delete then Undo kept the recording. ✅ TESTED BY CLAUDE 2026-12-11 on the OP9: in-app trash + Undo, restore, empty, bulk, restart, transcript trash/restore. Untested on a phone: the 24-hour timeout, low space, SD card. -->

### Highlights

The ten changes on the What's New card (owner-approved selection, 2026-12-03). The detailed entries follow below.

- **A fresh look.** New recording cards with the contact's photo and an in/out arrow, search on top, filters on one row,
  swipe between tabs, Transcribe and Summarise as icons in the player, a live card on the Hub while a call is recording,
  a choice of start page (Settings ▸ App ▸ "Open the app on"), system colours on by default (Settings ▸ App ▸ "Use system
  colours"), and a tidier Settings. The "Show requirements" switch is now an ⓘ on the Summaries card.
  <!-- 🧪 VERIFYING (BabApps 128-131, 133, 135, 137, 113): look through Hub, Recordings and a recording on a phone. -->
- **One search finds a call by name, number, tags, summary or what was said.** Best matches first, and a number is found
  in either form (with or without the country code) and in Arabic-Indic, Persian or Bengali digits.
  <!-- 🧪 VERIFYING (BabApps 134, C149, N2-107, N2-138, #313): unit-tested; search a few calls on a phone. -->
- **Turkish and Traditional Chinese, plus Cantonese and Hindi transcription.** CallVault's screens are in Turkish and
  Traditional Chinese (thanks to junyou1998); calls can be transcribed in Turkish, Cantonese and Hindi; Chinese
  transcripts come out in Traditional characters on Hong Kong and Taiwan phones.
  <!-- 🧪 VERIFYING (BabApps 117, 120, 125, 127, 139, PR #91): Hindi is checked with a text-to-speech sample only, and
  Cantonese has had no native-speaker check. They can be chosen; their quality is not claimed. -->
- **A call cut off when CallVault was closed: CallVault tries to repair it.** If the file will not open, CallVault repairs
  it by itself or when you tap "Repair it", keeps the original until you delete it, and says on the Hub what it saved
  ("Cut-off calls to check"). Rescued calls get their Drive copy and transcription.
  <!-- 🧪 VERIFYING (G02-E, G02-E2, BabApps #432, C46, #193, N2-028): emulator and unit tests; a repair that can only use
  the audio says "please check it". -->
- **You are told when a call is not recorded, and why.** One "Calls are not being recorded" alert per outage; each failed
  call is named on the Hub by its time with the likely reason (microphone access off, audio sent to Bluetooth, another
  app using the microphone, one side silent); a "Ready, but at risk" card lists what may stop the next call; calls missed
  before the first unlock after a restart are counted and told (Android still does not let CallVault record them);
  force-stops, a lost Phone permission and a switched-off alert channel are told too.
  <!-- 🧪 VERIFYING (R1, C36, #360, N28, N44, #388, #416, N38, #409, N16b, R5, R29, #374, G07-C, N2-019, G07-D, G08-A1,
  N2-020, G12-C): emulator gates; needs the OP9 pass. -->
- **Your stars, notes, tags and transcripts are kept, and nothing is deleted without asking.** Merging, un-merging and
  renaming a call (even in a file manager) keep its star, notes, tags and transcript; CallVault asks before unstarring
  ("Unstar this recording?") and before a shorter clean-up period deletes anything ("Delete recordings sooner?"); an
  older CallVault installed over a newer one leaves your library alone ("This CallVault is older than your data")
  instead of wiping it.
  <!-- 🧪 VERIFYING (G01, rf/datafix, G09-B, N2-023, N2-024, G17-C, N2-047, BabApps #447, G11-A, G11-A2). The 2.5.2
  database versions have no downgrade path (pinned by a guard test); never hand a build older than 2.5.2 to a 2.5.2 user. -->
- **Transcription and summaries are steadier.** Automatic transcription waits while you are on a call, while the phone
  is hot or while Battery Saver is on and the phone is not charging; it can be limited to calls on one SIM; a call kept
  only in Drive can be transcribed (a temporary copy is downloaded); a summary can suggest up to three tags; cloud passes
  resume without repeating or dropping speech at the seams; the speech model is not deleted by one tap.
  <!-- 🧪 VERIFYING (G10-C, R10, R37, R38, #369, #377, #378, G10-F2, C69, #216, PR #85, #109, BabApps 136, C168, C172,
  N2-117). Not "low battery": the code waits for Battery Saver and heat. -->
- **Wireless debugging: fewer surprises in the built-in mode.** CallVault can stop Android forgetting its pairing after
  7 days ("Stay paired for good?"); CallVault tells you when Samsung Auto Blocker or Android 17 blocks Wireless
  debugging, and what to tap; when Wireless debugging is switched off it asks whether that was you instead of guessing;
  after a restart away from Wi-Fi it tries to bring the recorder back by itself when Wi-Fi joins.
  <!-- 🧪 VERIFYING (keep-pairing, rf/autoblocker, #418, N2-068, N2-113, #407, #92, C115, rf/a17transport, #143, #115,
  C99, #246, #408, N2-037, N2-038, G04-A..D). The Auto Blocker and Pixel 8 builds have not been confirmed by their
  reporters: "tells you", never "fixed". -->
- **App calls and Wi-Fi calls.** A list in Settings ▸ Recording lets you mark any app as a calling app (or switch one off);
  LINE calls are recorded on phones where LINE never enters call mode; an app call shows one notification; muting and
  unmuting yourself during an app call keeps both sides of the call and of the recording. On Android 14 and newer, when the other side of a
  Wi-Fi call does not come through, CallVault now tries to record it from the call's sound on any phone, not only
  Samsung. With "Keep recording if the helper stops" on, or wherever that cannot act, 2.5.1's Samsung route runs as
  before. It can be turned off
  in Settings ▸ Recording ▸ "Record Wi-Fi calls with both sides"; turned off, such a call is saved with your side only
  and says so.
  <!-- 🧪 VERIFYING (G03-C, N2-067, #428, BabApps 108, BabApps 123, rf/mute, rf/quietretake, N30, #390, G03-B, N2-009, #192;
  Wi-Fi calls: #393, G02-D3 rounds 1-6, switch ON by the owner's decision of 2026-12-04, -PwifiCallSwitch=false builds it
  off). The Wi-Fi-call switch is unit- and emulator-tested only; whether the far party hears you on a named non-Samsung
  phone (OWNER-ASKS A1/A7) is not yet checked on a real Wi-Fi call. -->
- **Mobile data and roaming are respected.** Drive backup can wait for unmetered Wi-Fi ("Back up to Drive only on
  unmetered Wi-Fi"); an update on mobile data says its size and asks first; Drive, updates, model downloads and cloud
  transcription wait while you are roaming.
  <!-- 🧪 VERIFYING (R20, #371, G17-A2, #370, R19, R25, G16-C, G16-D). Owed: the G17-A2 U6 run on cv-a14 (Wi-Fi off with
  cellular, Wait / Use mobile data, roaming banner). -->

### Also in 2.5.2 (CHANGELOG only, not on the card)

- **App-call mic diagnostics read the real phone (BabApps #523b).** The debug report's AudioFlinger track lines now read the OnePlus 12's row layout (they said "no rows"), a call's track look gives one result (no late line plus rows), the guard's "capture list unreadable" line names the call app's uid, why the read failed and how many readings were lost, and a call's diagnostics are no longer written twice in the debug log. Log text only; recording is unchanged.
  <!-- 🧪 VERIFYING (#523b): fixture tests from the OnePlus 12 dump; check a real app call with the debug log on. -->
- **No false "can't record" notices while the phone starts up.** After a restart CallVault gives itself a few minutes to come
  up before it says calls are not being recorded, the notification reads "starting up" meanwhile, and one notice tells the
  cause if it really failed (at once when nothing at start-up can fix it). The lock-screen "can't record yet" notice is
  shown only while the phone is locked, and "ready" clears the start-up warnings.
  <!-- 🧪 VERIFYING (BabApps #538): unit- and Robolectric-tested; the 120 s and 3 min limits are 📐 CALCULATED from one OnePlus 12
  boot. To settle it: restart the OnePlus 12 twice (unlock at once; leave it locked for 2 min) and report what the shade shows. -->
- **Wireless debugging only during calls (Wi-Fi only).** A new choice for the built-in mode: Wireless debugging stays off
  between calls, and CallVault turns it on when a call starts and off after. Calls are recorded only on Wi-Fi networks
  you allowed, the first seconds of a phone call may be missed, and app calls (WhatsApp, Telegram and others) may not be
  recorded in this mode. Its pairing refresh and the "Turn off USB debugging" button are described below.
  <!-- 🧪 VERIFYING (#124, G04-E, G04-E2): emulator only; the app-call check D-H7 has not run. Owner 2026-12-03: it goes on
  the What's New card only if D-H7 passes before release. -->
- **Shizuku mode no longer freezes or crashes when Shizuku stops answering.** Leaving Shizuku mode while Shizuku hangs no
  longer crashes CallVault; Settings and the Hub read Shizuku's state off the main thread and show "Checking Shizuku…" or
  "Shizuku is not answering. You can still switch back to CallVault's own mode." instead of freezing; a silent Shizuku is never
  counted as "stopped" or as the cause of a missed call.
  <!-- 🧪 VERIFYING (BabApps #505, #506): reproduced and fixed on an emulator; not seen on the reporters' phones. -->
  <!-- Removed from the notes 2026-12-07 (owner): the #400 recorder takeover was refused on the OnePlus 12 (PROOF
  STILL_LISTED, test B2 with handoff_end_for_good) — it fails safely, as 2.5.1 did, but it is not claimed. -->
- **A call that never connected leaves no empty file behind.** A kept call that holds only a few bytes of header and no
  audio (an outgoing call to a number that never rang through) is removed when it is saved, the same way a cut-off one
  already was, and the log says how small it was.
  <!-- 🧪 VERIFYING (BabApps #334): unit-tested; on a phone, call an invalid number while the folder is unavailable and check
  that no empty recording appears. -->
- **A recording whose capture broke is no longer marked as checked and fine.** If the part of CallVault that reads or
  saves the audio stopped with an error, the call is never counted as "Verified"; it stays unchecked.
  <!-- 🧪 VERIFYING (BabApps #185): unit-tested; needs the debug capture fault on an emulator or phone to see it end to end. -->
- **Phone storage.** An early "Phone storage is almost full" warning, "Phone storage is full" explained, and "Recordings use
  about N on this phone" in Settings.
  <!-- 🧪 VERIFYING (R2, #361, G16-D). -->
- **Privacy and security.** A plain-http transcription server asks first ("Send calls without encryption?"); a recorder
  that CallVault did not start is blocked and told; CallVault's data is kept out of cloud backup.
  <!-- 🧪 VERIFYING (G13, G13-A, G13-C, R32, C87, N2-152). -->
- **More languages for alerts.** Alerts that were still in English are translated in all 17 languages (machine
  translations, marked for a native-speaker check).
  <!-- 🧪 VERIFYING (N2-095, W0/#444). -->
- **Ask mode decides for you after a time you choose (BabApps #548 / #468, GitHub #94).** In Settings ▸ Recording ▸ "When a
  call ends" ▸ "Ask me: keep or delete", "If I don't answer" is Keep it, Delete it or Keep asking, and "Decide after" is 1 hour,
  6 hours, 24 hours, 3 days or 7 days. "Also ask when I open CallVault" opens a full screen of the calls still waiting, in
  the app's colours, each time you come into the app: search by name or number, filter (All, Incoming, Outgoing, No contact),
  sort (newest, oldest, longest, shortest), tick calls, and Keep or Delete the ticked or the shown calls; Later hides it until
  you next come in. "Delete all shown" and "Select all shown" leave out starred, marked, tagged, noted and transcribed calls;
  deleting one you ticked by hand always asks first. A Delete there reads "Recording deleted" with Undo and is final after 10
  seconds or when the list closes, and survives turning the phone.
  "Back up waiting calls right away" (on by default) sends a waiting call to Drive at once; a timeout Delete removes the Drive
  copy too, but only if it is still the file this phone uploaded, and a call you starred, tagged, noted or transcribed is always
  kept. Keep asking needs backup on; turning backup off asks first. Choosing a shorter time asks "Delete unanswered calls sooner?".
  A Keep or Undo that comes too late is told so ("This call was already deleted when its time ran out." / "Too late to undo:
  this call is being deleted.").
  <!-- 🧪 VERIFYING (BabApps #548, #468, GitHub #94): unit-tested only. To settle it: on the OnePlus 12 make a real call in Ask mode
  with backup on and check the Drive copy appears at call end; let a Delete timeout pass and check the Drive copy goes; edit the
  Drive copy first and check it stays; open the app and check the waiting list; with backup off check the call stays phone-only. -->
- **Playback notification with controls on the lock screen (GitHub #96, BabApps #536).** While a recording plays, CallVault
  shows "Playing" / "Paused" with Play, Pause and Stop in the notification and the lock-screen media card, and headset buttons
  work; the lock screen shows "Call recording" instead of the name. Playback never starts during a call: the notice says
  "Playback waits until the call is over" and Play comes back by itself when the call ends. A paused notice closes itself after
  10 minutes with CallVault off screen, and the player in the app keeps its place; Play in the app brings the notice back. With
  the app lock on, Play is offered only while CallVault is open and unlocked, and no Play is offered on a locked phone.
  <!-- 🧪 VERIFYING (BabApps #536, GitHub #96): JVM tests and the cv-a16 emulator only. To settle it on the OnePlus 12: Play, go
  Home, Pause, swipe the player away and check it ends after 10 minutes; lock the phone and check there is no Play, unlock and
  check it is back; also Play, Pause, then lock: the lock-screen card must show no Play (owner's OP12 test 2026-12-09 found
  Play there; fixed in rf/fix-96-lock, emulator only); press Play during a call and check the notice stays with "waits", then
  Play after hang-up. Not guaranteed:
  a visible Stop on every maker's media panel (OxygenOS 14 shows none; check OxygenOS 16). -->
- **After a restart away from Wi-Fi, recording comes back in the built-in mode (BabApps #554).** With "Keep recording off
  Wi-Fi" on, CallVault now adds each Wi-Fi network the phone joins to Android's list of networks where wireless debugging is
  allowed (Settings ▸ "Trust each Wi-Fi you join", on unless you switched it off), so after a restart the recorder starts by
  itself on any of them, with no prompt. The note that said "Any network will do" is corrected; when the recorder cannot start,
  the Home card and the call notice say why (no Wi-Fi yet, or this Wi-Fi is not allowed) with "Allow this Wi-Fi" and "Open
  Wireless debugging" buttons; app calls missed while the recorder is down are told once per outage. If Android switches
  wireless debugging on by itself while a network is being added, CallVault switches it back off.
  <!-- 🧪 VERIFYING (BabApps #554, a tester, Motorola edge 70 fusion): JVM tests and shell-level checks on cv-a16/cv-a17.
  Only a real phone proves it: restart the phone away from Wi-Fi, join a Wi-Fi it joined before, and check the next call
  records with no prompt; on Android 17 the hidden-server check (NEW-HIGH-5) needs a real Android 17 phone. Shizuku mode has
  the same gap: BabApps #555. -->
- **Settings dropdowns look like menus.** A dropdown opens as a rounded card with a shadow; the chosen option is a coloured
  pill with a check, and each option shows its description. The "Voice call" description typo ("a phone calls") is fixed.
  <!-- 🧪 VERIFYING (rf/feat-dropdown): cv-a16 screenshots only; open Settings ▸ Audio source on the OnePlus 12. -->
- **Less load on the phone during calls, and fewer freezes (BabApps #543 / GitHub #97, #325, #545).** CallVault no longer asks
  Android for its full list of every app's microphone permission, which could freeze some phones for about 4 seconds; it asks
  only about the microphone. Detecting a Wi-Fi or app call, naming the caller, and checking who else is recording now ask
  Android's heavy system reports far less often, and only
  fall back to the full report when the quick answer is unavailable. Detection and recording work the same.
  <!-- 🧪 VERIFYING (BabApps #543, #325, #545 S1-S3, GitHub #97): unit- and guard-tested; nothing counted on a phone. To settle it:
  make one WhatsApp and one carrier call on the OnePlus 12 and check the phone does not stutter and both sides are recorded.
  Not done, by design: the 2-per-second call-state check (H2, M1) is unchanged. -->
- **Custom file names keep contact and number, and the preview shows the real date (BabApps #464).** A name template with
  {direction} before or after the date now keeps the contact and the number; an empty contact or number no longer leaves a
  stray "_" or "-" (only for templates with the full {date}); the preview under the template shows the real form, with the
  milliseconds and the phone's time zone, and a line explains them.
  <!-- 🧪 VERIFYING (BabApps #464): unit-tested; the help line is in every app language. To settle it: set a custom
  template, record a call with and without a contact name, and check the file name and the list. -->
- **Security fixes (BabApps #546).** With the app lock on, the after-call question shows no name or number before you unlock;
  a locked phone no longer starts playback from the lock screen or a headset (Pause and Stop still work); Delete, Keep and Keep all
  ignore a tap made while another app's window covers the button, and say why; new installs hide recordings from other apps
  by default, and existing installs keep their setting and see a one-time "Hide recordings from other apps?" card; stray boot
  and phone-state signals can no longer end a recording or run the boot steps twice.
  <!-- 🧪 VERIFYING (BabApps #546): JVM tests, lint and a debug build only. To settle it on the OnePlus 12: app lock on, end a call
  in Ask mode and check the card and notification say "Call" only; lock with a recording paused and press Play on the lock
  screen and a headset; with a screen-filter app on, tap Delete in the pop-up (toast, nothing deleted); with a picture-in-picture
  window up, Delete still works; a fresh install shows the hidden-recordings marker, an install-over shows the card once. -->


### Added

- **"Only during calls" keeps its pairing.** Android forgets CallVault's Wireless-debugging pairing about a week after its last
  full connection, and a Wi-Fi-only connection does not count. For a user of "Wireless debugging only during calls" who did not
  choose "Stay paired for good", CallVault now makes one short full connection about a day before that, on a trusted Wi-Fi only,
  and reads Android's own record to check that it counted. It is not tried again once two tries in a row changed nothing, and a
  listener a try could not close is closed at the next trusted join.
  <!-- 🧪 VERIFYING (BabApps #496), emulator proof only. 🧪 UNTESTED ON A PHONE: whether a loopback full connection moves our key's
  "last connection" on a phone with USB-debugging authorisation on (the emulator's adbd runs with authentication off), and the
  recorder-death rate on `tcpip:` and `usb:` on real phones. Check on a rooted phone with the 7-day timeout ON, or on any phone:
  `adb shell dumpsys adb` before and after a try shows our key's lastConnection. Also not built yet: the "Android forgets the
  pairing around <date>" notice and the dialog's own "Stay paired" offer; the existing Home question still asks. -->
- **[Turn off USB debugging] in the "only during calls" choice.** When CallVault itself turned USB debugging on (never when you
  did), the choice dialog offers to turn it off with the mode, so the debugging service really is down between calls. In this
  mode a USB debugging you turned off is no longer switched back on, and no recorder restart is started for it between calls.
  <!-- 🧪 VERIFYING (BabApps #497): choose the mode with USB debugging on that CallVault enabled; the button turns it off and the
  service stays down between calls; a call still records. Not tested on a phone. -->
- **Suggested tags on a call's summary.** When a call is summarised, the summary card now offers up to three tags as
  chips under the Tags box, in the summary language. Tap one to add it as a normal tag (searchable, and merged with a
  tag you already wrote the same way); tap its × to dismiss it, and it stays dismissed when the summary is written
  again. Nothing is ever added by itself, and calls summarised before this have no suggestions until they are
  summarised again. Long calls ask for tags only in the final merge step.
  <!-- 🧪 VERIFYING (BabApps item 136): summarise a short call and a longer one on a phone, check that the chips look
  sensible, accept one (it appears in Tags and in search), dismiss one, re-summarise, and check it does not return.
  Tag quality is only checked on ten test calls on a computer (23 of 28 tags useful); it needs the owner's check and
  then a native speaker of a target language, and stays 🧪. The regression set on the final prompt has not been run. -->
- **Two more ways to support CallVault, and a clearer Support dialog.** The Support dialog now lists Ko-fi, PayPal,
  Buy Me a Coffee and USDT (TON) as four rows (no Donate menu any more). USDT opens a page with the wallet address in
  full, a Copy address button and a warning that only the TON network works; Back returns to the list.
  <!-- 🧪 VERIFYING: tap Support: four rows; "USDT (TON)" shows the address and Copy address puts exactly
  UQBmQTlgwFi09QZAnwgyDFv_6OL9qqXVt-JZDxcD2adqIiJ- on the clipboard; Back returns to the list. -->
- **Hindi can now be picked as the transcription language.** It is in Settings, in the per-call language question and
  in the summary language list, and a phone set to Hindi pins it by default. Before, a Hindi call could only be
  transcribed under another language.
  <!-- 🧪 VERIFYING (BabApps item 139, not shipped): checked on one phone with a text-to-speech sample (real Devanagari
  text, pinned Hindi, cloud and on-phone). Quality on real Hindi calls still needs a native Hindi speaker. -->
- **Developer builds: opt-in flags that shrink the native build output.** `-PagentNativeNoDebugInfo=true` builds the
  native code without debug info (about 90% less build output); `-PagentAbi=<abi>[,<abi>]` picks the ABIs (default and
  releases stay arm64-v8a only). Both are refused with a release build unless `-PagentAbiAllowRelease=true`, and mark
  the version name `-nodbg` / `-abi`. Nothing changes in the app or in release builds.
  <!-- 🧪 VERIFYING (BabApps item 141, not shipped): the default ABI list is guarded by a unit test, and a release-signed
  flagged build ran one transcription and one summary on the OP9. Settled by the next release build still having
  arm64-v8a only and no suffix in its version name. -->


### Fixed

- **Small notice, wording and background fixes (item-7 batch B3).** The "Calls may not be recorded" notice drops a reason the Home card
  has already dropped, at once, instead of keeping it up to a day (row 158). The "Unstar this recording?" dialog says "today" or
  "tomorrow" correctly after midnight while it is open (row 54). The model row's "Waiting for Wi-Fi" note follows a Wi-Fi drop while
  the screen is shown (row 125). Empty answers from Android within a minute of each other no longer wipe the remembered app language (row 55). A summary finds
  the caller's name from that one recording, not by listing the whole library (BabApps #382, R45). A Summarise tap skipped because an
  older name is still waiting no longer resets the failure count (row 118). A cloud error reply that stalls is cut off at its 5 s limit by closing the connection
  (row 104). Repeated phone-number data refreshes queue once (row 39). The unused `WirelessDebuggingPolicy.mayRelease` is gone
  (C181, BabApps #328).
  <!-- 🧪 VERIFYING (158, 54, 125, 55, R45/#382, 118, 104, 39, C181/#328): unit tests only; no phone or emulator run. Needs a look at the
  unstar dialog across midnight and the model screen's Wi-Fi note on a phone. -->
- **Clean-up and Drive backup are safer with your stars and with slow storage.** A call you starred in only one of the two folders (the phone or Drive) is now kept in both: clean-up no longer deletes the copy in the other folder, and when it cannot read the other folder's marks it keeps the copy and says so in the log. When you delete one copy of a call and the phone refuses it while the other copy cannot be reached, the next start only retries the one it could not reach. A folder or Drive that does not answer is now waited for a few seconds and then treated as "unknown", so nothing is deleted on a guess. A "transcribe only" import no longer says its audio was deleted while CallVault has not yet confirmed the recording and is still keeping the file. A catalog scan that was waiting for a network stops waiting when you switch to phone-only storage. The Drive backup reads the recordings folder once instead of file by file, and stops (deleting nothing) when it cannot read it. (BabApps #528 rows 27, 49, 50, 62, 93; #381) 🧪 VERIFYING: unit-tested only; nothing here has been seen on a phone.
- **When the phone closes CallVault, it now comes back by itself and tells you.** Honor's power manager (SmartClean, PowerGenie), the
  cleaners on Xiaomi and vivo, and some memory kills close CallVault's app while its service runs. On Honor the phone also leaves the app
  "stopped", which CallVault used to read as your own Force stop: it stayed down for hours (6 h and 16 h seen), calls were missed, and
  it said "You stopped CallVault". The recorder now tells the phone's closing from your Force stop, brings the app back about 30
  seconds later without opening anything (at most 6 times in 24 hours, and it tells you when that is used up), keeps respecting a real
  Force stop, and the first time it happens CallVault shows a card and one notification naming the phone's feature and where to switch it
  off. When the day's returns are used up the recorder posts a notice itself, so you are told even though CallVault is closed. (BabApps #533) 🧪 VERIFYING: unit-tested only; the return itself is unmeasured on an Honor phone.
- **Muting yourself during an app call no longer costs your side.** On some phones WhatsApp re-opens its microphone in
  a different mode after a mute, and then either your side of the recording went silent or the other person stopped
  hearing you. CallVault now asks Android to let its recorder share the microphone with the call app for the length of
  the call (no root, no new permission; removed at hang-up, other apps' entries untouched), checks every few seconds
  that it is still allowed, and takes your side back after a silence. If a phone ignores that, CallVault stops the
  recording so you stay audible, keeps what was saved, and says so. (BabApps #522) ✅ VERIFIED 2026-12-07 by the owner
  on a OnePlus 12 (WhatsApp mute calls and a Telegram call, both phones' recordings checked); other phones unconfirmed.
- **A bug report now shows what the call app did with the microphone.** For an app call (WhatsApp, Telegram and so on)
  the always-on log says, with the time into the call, when the call app's microphone started, changed mode (voice-call
  mode or plain mic) or was silenced by Android, which of the phone's microphones CallVault's own capture is using and
  when that changed, whether CallVault's recorder is allowed to share the microphone, and, when CallVault cannot tell
  which app is the call app, every other app that is capturing. The debug report's microphone section also lists the
  last recording events Android itself logged (time, source, silenced or not). At your first mute of a call and at the end of it, the log also lists which recording tracks Android had silenced. Package names and audio sources only,
  never a phone number or a contact name. Nothing about how calls are recorded changes. (BabApps #523)
  <!-- 🧪 VERIFYING (BabApps #523): unit-tested only; make an app call and read the always-on log and the debug report. -->
- **The recording buzz now tells Android what it is for, so it is not dropped.** The start, pause, resume and end buzz
  and the error buzz now carry an explicit vibration type, so Android no longer treats them as unknown and drops them,
  and they still respect Do Not Disturb, a muted notification channel and CallVault's own vibration switch. Thanks to
  @Anomaloid, whose pull request (#95) found the cause. (BabApps #394)
- **After a restart away from Wi-Fi, the recorder now tries to come back by itself once Wi-Fi joins.** On a Pixel 8
  (Android 17) the recorder stayed down for hours after a restart even though Wi-Fi came back and a call was lost.
  When Wi-Fi joins and the recorder is still down, CallVault now switches Wireless debugging off and on once (never if
  you turned it off yourself, never during a call, and not again on a network where Android already refused it),
  keeps looking for the connect port where a cut-short search stopped instead of giving up, waits longer between
  tries while Wireless debugging offers nothing, and, if it is still stuck, the status notification says: "Wi-Fi is
  connected but the recorder is down. Tap Allow if Android asks about wireless debugging on this network." The debug report now records each Wi-Fi join with the
  recorder down, the toggle, the port search and the waiting, with logging off too.
  <!-- 🧪 VERIFYING (BabApps item 143): a test build for the Pixel 8 reporter. Settle it by restarting the phone away
  from Wi-Fi, joining Wi-Fi, and checking the recorder comes back (or the notice appears) and the debug report shows the
  "Wi-Fi joined while the recorder is down" lines. Why Wireless debugging publishes no service on that Wi-Fi is not proven;
  the new lines are meant to show it. Not tried on a Pixel or Android 17. -->
- **Calls keep their transcript and notes when the file is renamed or forgotten; split app calls and renamed files are
  offered, never changed by themselves.** A recording renamed in a file manager is recognised by a fingerprint of its
  bytes and keeps its transcript, notes, star and tags. When a refresh forgets a call, its transcript, summary, notes and
  tags are kept under a key of their own (never deleted, never given to a new file of the same name); a new file that
  looks like it gets a quiet "attach its transcript and notes?" offer, and nothing moves until you tap Attach. A WhatsApp
  (or other app) call cut in two by a phone call gets a quiet "join these two parts?" offer; nothing is merged without
  your tap. A 0-byte Drive copy that is still empty after a day is replaced by a whole copy. "Delete if I don't answer"
  never deletes a call whose question was never shown. A cloud transcription held back for mobile data starts when the
  switch is turned on. Long recordings that declare no length are transcribed in streamed windows.
  <!-- 🧪 VERIFYING (rf/datafix): not confirmed on a phone. Rename a call in a file manager and pull to refresh; answer a
  phone call during a WhatsApp call and tap Join; delete a call in a file manager and re-create a file of the same name.
  NOTE: the Recordings database is now version 4 (fingerprint column). An older APK installed over a newer one cannot
  open it and rebuilds the catalog destructively (Room's fallback), which loses the merge manifests (un-merge) and the
  fingerprints; transcripts and notes live in another database and are not touched. Do not downgrade over a build that
  has merged calls. -->

- **Resilient recording: a mid-call rebuild that comes back with another channel count or sample rate no longer garbles the
  rest of the call.** The rebuilt capture is converted to the first capture's shape (mono is doubled, stereo averaged, the
  rate resampled), so the call stays in one file at the right speed. Before, the rest of the call played at double or half speed.
  <!-- 🧪 VERIFYING (review C117): unit-tested converter, resampler and non-blocking pipe writer; never run on a phone with a forced route change. -->
- **Resilient recording: more than three route changes in a long call no longer end the recording.** The rebuild budget
  now counts quick failures in a row, not rebuilds over the whole call (a capture that ran 30 s or more gives them back),
  and the capture pipe is closed once, not twice.
  <!-- 🧪 VERIFYING (review C116): pure decision unit-tested; the native drain was not changed and was not run on a phone. -->
- **Resilient recording: a recording whose encoder is slow to finish is no longer published without its end.** If the
  encoder is still writing when the call ends, the call end does not wait; the file is finished in the background (up to
  60 s) while the app stays up with a quiet "Saving…" notice, then saved with the usual name, after-call question and
  routing. If the encoder never finishes and the file does not open, the call counts as failed with a specific notice
  (all 17 languages) and the raw audio is kept, never deleted. A hang-up that drops the capture is no longer reported as
  "stopped early".
  <!-- 🧪 VERIFYING (review C110): unit-tested; the slow-encoder case was not reproduced on a phone. -->
- **Resilient recording that ends early mid-call is no longer shown as recording or counted Verified, and a normal
  hang-up is not mistaken for one.** The notification and the call's outcome say it stopped early (new message in all 17
  languages), and the call is counted as a failed recording, not a verified one.
  <!-- 🧪 VERIFYING (review C33 engine half): unit-tested hand-over and the hang-up race; not seen on a phone. -->
- **Summaries no longer show stray fragments such as "decisions]: [" as a bullet.** A small model could write a piece
  of the summary's own structure into a list (seen in Persian). Such items are now dropped when the summary is read;
  ordinary sentences that mention "decisions" stay.
  <!-- 🧪 VERIFYING (BabApps item 144): covered by unit tests and one re-summarised call on a phone (unchanged); settle
  it by summarising a few Persian/Hebrew calls and checking no bracket-only or key-name bullets appear. -->
- **A call whose transcript is only "foreign foreign…" is no longer saved as a finished transcript, and the transcript
  page no longer shows 0:00 / 0:00 before you press play.** When whisper cannot read the audio (wrong language, or
  silence) it can fill the call with one repeated word. CallVault now tries the other decoding settings first; if the
  result is still one repeated word or only tags such as [Music], nothing is saved, the call shows as not transcribed and
  a notification says the language setting may be wrong or the audio is empty. The line in the debug log names the
  language, model, length, loudest level and the repeated word. The transcript page now shows the call's length before
  play, and a recording whose file declares no length gets one read from its contents.
  <!-- 🧪 VERIFYING (BabApps item 139, not shipped): the guard is covered by unit tests only; it did not fire on the test
  phone because clean speech decodes fine under any pin. Open a transcript before pressing play: the right-hand time
  should be the call's length. A real junk transcript (wrong language on a noisy call) would settle the guard. -->
- **A big backlog now copies to Google Drive at a sensible pace, and Drive having a bad moment no longer takes
  CallVault down with it.** On a phone with thousands of recordings waiting, "Copying recordings to Drive" managed about
  ten files an hour, "Stop for now" could take 20 minutes, and Android closed CallVault fifteen times in six days each
  time Google Drive's own process died. The copy now runs in a process of its own, so only that part is closed when
  Drive dies; it no longer re-reads the whole Drive folder for every file; a file that gets no answer from Drive for a few
  minutes is left for the next run and the copy moves on; and "Stop for now" stops within a few seconds. Every copy
  now writes a line (size, time per step, result, files per minute) to the debug report, even with logging off. If the
  copier process cannot read the Drive folder, the run now copies in the app itself instead of giving up; a failed
  start is retried within minutes (never hours); changing the upload time or schedule starts it fresh; a recording
  is deleted from the phone (Drive-only mode) only after Drive reports a file of the same size; and every failure,
  with its reason, is written to the debug report. A Drive folder with well over a thousand files no longer makes the
  copier wait three minutes for a reply that cannot arrive: the list now travels in a file, a reply that is too big
  fails at once with its size, a copier that failed today is not asked again until tomorrow, and a copy Drive reports
  as 0 bytes is counted as unverified and checked again next time. The library no longer re-reads itself after every
  copied file.
  <!-- 🧪 VERIFYING: with a few hundred recordings waiting for Drive, start a copy and read Settings ▸ Debug ▸ report,
  "Drive copies (always on)": files per minute should be far above ten. Press "Stop for now" mid-copy: it should stop in
  seconds. Kill Google Drive (Settings ▸ Apps ▸ Drive ▸ Force stop) during a copy: CallVault stays open and the copy goes
  on with the next file. With a Drive folder of 1400+ entries the log should show "list reply read: N entries … (through
  a file)" and no three-minute wait. Not yet seen on the Honor phone that reported it. -->

- **The Drive upload now runs at the time you chose, however often the app restarts.** Every app start, finished call
  or Settings change used to re-set the daily/weekly upload and could move it: on a test phone it ran three minutes
  early, and a later re-set showed a day away. Now, when the schedule itself has not changed, the waiting upload is left
  exactly as it is; it is set up again only when you change the time, day, schedule or where recordings go (or if it was
  lost). Every decision is written to the debug report ("scheduler: signature unchanged → KEEP, next run in N min" or
  "signature changed … → re-enqueued"), even with logging off.
  <!-- 🧪 VERIFYING (BabApps item 138, not shipped): set a daily upload about 10 minutes ahead, restart the app and open
  Settings a few times: Settings ▸ Debug ▸ report, "Drive copies (always on)" keeps saying "KEEP, next run in N min" with
  N falling by one a minute, and the upload starts at the chosen minute, not before. Change the time: one "re-enqueued" line. -->

### Added

- **Choose the page the app opens on.** Settings ▸ App ▸ "Open the app on": Hub (the default), Recordings, Transcripts
  or Summaries. The app always opens there; Back from that page still goes to the Hub, where the status card is one tap
  away. Note: the app no longer reopens the section you were last in; with the default (Hub) it always opens on the Hub.
  Tapping a notification, or "Open" after importing audio, still goes where it says.
  <!-- 🧪 VERIFYING (BabApps item 133, not shipped): pick Transcripts in Settings ▸ App, close the app from Recents and
  open it again: it opens on Transcripts; Back goes to the Hub. Repeat for Recordings and Summaries; pick Hub and it opens on the Hub. -->
- **Settings: Transcription and summaries in one section, an editable summary language, and Settings as a full page.**
  "Model and language", "When to transcribe" and "Summaries" are now one card, "Transcription and summaries", with the
  three as sub-headings. The summary language is a setting of its own: "Same as the call (default)" or one fixed
  language, and changing the transcription language no longer touches it. Settings opens as a whole page that slides
  in, instead of the narrower side panel.
  <!-- 🧪 VERIFYING (BabApps item 135, not shipped): open Settings from the gear: it fills the screen, back closes it.
  On the Transcripts and Summaries pages there is one card with three sub-headings. Pick Summary language ▸ English on a
  Hebrew call and summarise: the summary is in English; "Same as the call" gives Hebrew. -->
- **A new recording card, with the contact's photo.** Each call shows the contact's photo (or their initial on a
  coloured circle), with the app's logo on its corner for WhatsApp/Telegram calls. Tapping the photo opens the contact
  in your contacts app, or offers "Add contact" for a number you have not saved. The name is followed by small icons
  for where the call is kept (green phone + cloud = both, grey phone = this phone, blue cloud = Drive). Under it:
  the app, a blue "In" / orange "Out" label, and the time. The play button is now a wide pill with the call length;
  the star is at the top right and the ⋮ menu is under it, next to the transcript button. The same card is used on
  "All calls". The file size is no longer shown on the card (design L has no room for it).
  <!-- 🧪 VERIFYING (BabApps item 137, not shipped): open the Recordings list and All calls: a saved contact shows their
  photo and tapping it opens that contact; an unsaved number offers Add contact; long-press still selects and the
  photo then toggles the selection; play/pause in the pill, transcript button, star and ⋮ all work. -->

- **The recordings list: search on top, filters on one row, swipe between tabs.** The search field now sits above
  "Recordings | All calls", stays in place while the list scrolls, and is there on both views (before, it was hidden until
  there was a recording). The filter chips (sort, source, direction, tag, date, and Recorded/Missed on All calls) stay on
  one line and scroll sideways instead of wrapping onto several. Swiping left or right anywhere on the page switches
  between Recordings and All calls, in step with the switch (reversed on right-to-left languages; off while picking
  recordings).
  <!-- 🧪 VERIFYING (BabApps item 129, not shipped): open the Recordings page, type a name and scroll the list: the
  search stays on top. Swipe left/right: the tab follows. Scroll the chip row sideways: it must not change the tab. -->

- **A recording's screen: Transcribe and Summarise are icons in the player box, and long notes and summaries start
  folded.** The two icons sit at either end of the skip-back / skip-forward row (they keep their states: working,
  open, try again); the transcript icon is no longer in the header card with the star, share and delete. A finished
  summary shows its title and first three lines with "More" (the summary icon opens it too), and a long note shows
  three lines with "More"; a tap opens the editor, and a note you are typing in never folds under you.
  <!-- 🧪 VERIFYING (BabApps item 130, not shipped): built, not yet seen on a phone. Open a recording with a
  transcript and a summary, and one with a long note: both icons should be in the player box, the summary and the
  long note folded. Tap More / the summary icon to open them; start a transcription and a summary and check the
  progress rings; check a Hebrew/Arabic note and summary. -->

- **One search on the Recordings page now finds a call by its name, tags, summary or what was said.** Type a word and the
  list shows the calls that match by contact, number or file name first, then by tag, then by summary, then by
  transcript; each call appears once. A call found by a tag, summary or transcript shows a small line under its name
  with the tag or the words around the match (the match in bold). The last word you type matches as a start of a
  word. The Transcripts and Summaries pages keep their own searches. When a search finds nothing, the list now says
  No matches for "…" with a hint and a Clear search button, instead of "No recordings yet"; filters that leave nothing say
  "No recordings match these filters" with Clear filters.
  <!-- 🧪 VERIFYING (BabApps item 134, not shipped): built, not yet seen on a phone. On a phone with tagged,
  summarised and transcribed calls, search a contact name (no extra line), a tag (tag line), a word only in a summary
  and a word only in a transcript; check the order and that a call is not listed twice. -->
- **The day and the time can be used on their own in a custom file name.** Four new tags: `{day}` (20261112),
  `{day-}` (2026-11-12), `{time}` (143520) and `{time-}` (14-35-20), for example `{day-}_{time-}_{contact_name}` gives
  `2026-11-12_14-35-20_Dana.ogg`. `{date}` is unchanged, so no existing name changes. A custom name needs `{date}`, or a
  `{day}` followed by a `{time}` with one `_`, `-`, space or `T` between them, day first; a day or a time alone is
  refused with a message, because the list, merging and logs could not find the call's time again. The time always
  carries seconds, so two calls only share a name when they start in the same second. App calls keep their own name
  (#82).
  <!-- 🧪 VERIFYING (BabApps item 114, not shipped): Settings ▸ file name ▸ Custom, type `{day-}_{time-}_{contact_name}`;
  the example shows 2026-06-11_14-30-52_John Doe. Record a call: the file should carry that date and time, the list
  should show the right date and, for a saved call, the contact. Tried once on the OnePlus 9 Pro (Shizuku, one incoming
  call, 2026-11-16): file name, list row, rescan and old `{date}` rows all read right. Not yet tried on an outgoing
  call, an app call, a merge, or by anyone else. -->
- **WhatsApp and Telegram calls now show an in or out arrow.** The list and the playback screen show it beside the
  app's icon, the file name gets `_in_` or `_out_` before `_voip`, and the details file says `in` or `out`. Incoming is
  known because CallVault now hears the app's "incoming call" notification while it rings (it reads only that a call
  is ringing, never a name or number; it is switched on by itself while app-call recording is on). Outgoing is
  claimed only when that was heard to be silent and the app's own call notification says it was dialling. Any other
  app, or a call where nothing is certain, stays unmarked as before.
  <!-- 🧪 VERIFYING (BabApps item 113, not shipped): tried on the OnePlus 9 Pro (Shizuku), 2026-11-17, quick
  answers (ring 1-3 s): WhatsApp out and in, Telegram out and in each got the right arrow in the list and the right
  file name; nothing was wrongly marked in any round. Seen only once or twice per case. Not tried: Signal,
  Messenger, LINE, Viber, a declined or missed call followed by an outgoing one, standalone mode, the .json on a
  phone (the setting was off), other phones and ROMs. What would settle it: a week of real calls on the OnePlus 12
  with no wrong arrow. Adds an always-on listener entry under the phone's notification access.
  2026-11-17: the maintainer used build 20633 on his OnePlus 12 (standalone mode) with real calls: "the arrows look
  good". Notification access approved by him. -->

- **Cantonese (粵語) can now be chosen as the transcription language, for calls that mix Cantonese and English.** It
  works with the two large-v3-turbo models and with cloud transcription. It is hidden while the small model is
  selected, because small has no Cantonese; a call already set to Cantonese on small fails with a message that says
  to pick a turbo model. The transcript is stored in Traditional (Hong Kong) characters: the engine often answers in
  Simplified, so the text is converted afterwards, for Cantonese only. Summaries are written in Traditional Chinese
  characters. Cantonese is added in all 15 languages of the app.
  <!-- 🧪 VERIFYING (BabApps item 117, not shipped): the wiring is unit-tested only. Accuracy on real Cantonese with
  English words is unmeasured (OpenAI documents turbo as weaker on Cantonese); it needs a native Cantonese speaker
  to transcribe a real mixed call with a turbo model and judge it. Whether Groq and OpenRouter accept "yue" is not
  tried live. -->
- **CallVault's screens in Traditional Chinese (繁體中文), contributed by junyou1998 (PR #91).** Phones set to
  Traditional Chinese (Taiwan, Hong Kong or Macau) now get Traditional characters, in Taiwan wording, instead of
  Simplified Chinese or English, and 繁體中文 appears in Settings ▸ Language. Transcription pins Chinese for these
  phones. This replaces the machine-converted Hong Kong and Taiwan screens built earlier for this release.
  <!-- 🧪 VERIFYING (BabApps item 120 + PR #91, not shipped): the contributor's text is human-written; about 140
  strings added after the PR were translated by Claude in the same style and need the contributor's proofread. A
  Hong Kong reader should say whether Taiwan wording is acceptable there. -->
- **Chinese transcripts and summaries are written in Traditional characters on Hong Kong and Taiwan phones, and the
  conversion is now complete.** When transcription is pinned to Chinese and the app or the phone is set to
  Traditional Chinese (Hong Kong, Macau, Taiwan or plain Traditional), the transcript and the summary are converted to
  Traditional with the Hong Kong or Taiwan character forms; a phone set to Simplified Chinese is never converted.
  Cantonese used a hand-made table of about 250 lines that left rarer characters Simplified; it now uses OpenCC's full
  character and word lists (about 2,800 characters and 9,700 words, 280 KB in the app before compression), so a
  character with two Traditional forms follows the word (头发 → 頭髮, 发生 → 發生). Taiwan gets the character forms
  only, not OpenCC's Taiwan word swaps. The six file-name and Cantonese strings that were missing in the Hong Kong and
  Taiwan screens are added, so the translation check passes again.
  <!-- 🧪 VERIFYING (BabApps item 125, not shipped): unit-tested only. To settle it: set the app to 繁體中文（香港）,
  pin transcription to Chinese, transcribe a Mandarin call: the text should come out Traditional and the summary too.
  A native Hong Kong or Taiwan reader should judge the wording; the conversion data (OpenCC, Apache-2.0) is credited
  in NOTICE.md. -->
- **Turkish.** CallVault's screens are translated into Turkish (Türkçe), and Turkish can be chosen as the transcription
  language; summaries are asked for in Turkish. It shows in Settings ▸ Language and in Android's per-app language
  list. A phone set to Turkish now starts with Turkish pinned for transcription instead of auto-detect, like the other
  supported languages. (#84)
  <!-- 🧪 VERIFYING (BabApps item 127, not shipped): unit-tested only; the emulator could not be started, so the
  Turkish screens and the Settings ▸ Language picker have not been seen yet (set the phone or the app to Türkçe and
  look). The translation is machine-written and needs a native Turkish reader to skim it. Turkish transcription and
  summary quality is unmeasured (the app has not been run on a real Turkish call); a Turkish speaker should
  transcribe and summarise one before this counts as working. -->

- **Settings: Telegram group beside Support, system colours on by default, and "Show requirements" is now an ⓘ.**
  Settings ▸ Help and about ▸ About has a "Telegram group" row under "Support development". "Use system colours" is on
  for anyone who never set it (Android 12 and newer); a choice already made is kept. The "Show requirements" switch in
  the Summaries settings is gone: the ⓘ on the Summaries card opens the same requirements popup, whose "Don't show
  this again" box still controls whether it appears before the download (untick it there to bring the popup back).
  <!-- 🧪 VERIFYING (BabApps item 131, not shipped): unit-tested and compiled only; the phone check is part of the
  combined build with items 128-130. To settle it: About shows the Telegram row and it opens the group; a fresh
  install (or a phone that never touched the colour switch) follows the wallpaper colours; Summaries card ⓘ opens the
  popup with "Got it" and the checkbox; tick it, start a summary download and see no popup; untick it via ⓘ and see
  the popup again. -->

### Fixed

- **"Transcribe this call?" no longer repeats the contact's name, and the missing-model prompts take you to the
  right place.** The question now reads "Transcribing this call keeps your phone busy…" in every language. When no
  speech model is downloaded, "Open settings" opens Settings already on the speech-model card instead of at the
  top; and a summary blocked for lack of the summariser now has a "Download the summariser" button that opens the
  summary card in Settings.
  <!-- 🧪 VERIFYING (BabApps item 128, not shipped): on a phone with no speech model, tap Transcribe, then "Open
  settings": the model card should be open and in view. On a recording with a transcript but no summariser, the
  summary card should show the button and it should land on the summariser download. Not yet checked in the
  right-to-left languages by a reader. -->
- **An app call (WhatsApp, Telegram, LINE…) now shows one CallVault notification, and notifications follow the app's
  language.** During an app call two notices sat side by side, "Recording a LINE call" with Pause / Mark / Stop and
  "Recording VoIP call", and on a phone whose app language differed from the system language some were English next to
  Chinese ones. Now there is one notice with Pause / Mark / Stop, as on a normal call, and "Ready to record calls"
  returns afterwards. Every notification CallVault posts takes its text from the language chosen in Settings.
  <!-- 🧪 VERIFYING (BabApps item 123, not shipped): unit-tested, and tried on the OnePlus 9 Pro with the app set to
  Chinese. To settle it: make a WhatsApp call with recording on; the shade should show one CallVault notice, in the
  app's language. -->

- **Home no longer says "Ready to record" when the recorder is stopped and there is no Wi-Fi.** On a Pixel 8 with
  mobile data only and "Keep recording off Wi-Fi" off, the recorder could not restart after the app was stopped, a
  call was missed, and Home still read "Ready". Home now shows "Needs Wi-Fi to record" and says to connect to Wi-Fi or
  turn on "Keep recording off Wi-Fi"; tapping the card opens Settings. Nothing changes while the recorder is running or
  Wi-Fi is up.
  <!-- 🧪 VERIFYING (BabApps item 115, not shipped): with the recorder stopped (force-stop the app), Wi-Fi off and
  "Keep recording off Wi-Fi" off, Home should show "Needs Wi-Fi to record"; turning Wi-Fi back on should return it
  to Ready. -->

- **A call after you stop CallVault (Active apps → Stop) is no longer lost when there is no Wi-Fi, and you are told
  about the stop.** The recorder keeps running after a Stop, but the next call woke the app, which killed that
  recorder and tried to start a new one over ADB, which cannot work away from Wi-Fi. The running recorder now hands
  itself to the app when it starts, so it is reused. When you next open the app after a Stop or Force stop, a
  notification and a Home card say "You stopped CallVault — calls weren't recorded while it was stopped", once per
  stop. The "call was not recorded" line now names your own Stop too, instead of only "the phone or another app".
  <!-- 🧪 VERIFYING (BabApps item 115, not shipped): shown on the emulator only (same recorder reused after Stop and
  after Force stop, no ADB launch, notification posted). To settle it on a phone: stop CallVault from Active apps with
  Wi-Fi off and "Keep recording off Wi-Fi" off, then make a call; it should record. -->

- **LINE calls are now recorded on phones where LINE never switches the phone into call mode.** On a POCO F8 Ultra
  (HyperOS 3) a LINE call left no recording and no notification, because CallVault only starts an app call when the
  phone enters call mode and LINE does not. CallVault now also starts when LINE has a call-voice player and a
  call-voice recording running together for 2 seconds, and stops when both are gone. Only LINE is allowed to start
  this way; every other app starts exactly as before (#80).
  <!-- 🧪 VERIFYING (test build 2.5.1.1-line1, not shipped): make a LINE call on the POCO F8 Ultra; a recording should
  appear with both voices. Capturing in call mode NORMAL is unproven on that phone. If it still fails, the debug
  report now holds "normal-mode voice audio" lines (the "USB debugging switched off (always on)" section) that say who
  owned the audio and whether LINE matched, and "normal-mode app call capture health" with the first-second peaks. -->

- **Two leftover test switches are gone from Settings ▸ Help and about.** With debug logging on, that page showed
  "Skip mDNS when connecting" and "Force Wi-Fi-call capture route". They were maintainer tests, and the second one
  could make ordinary phone calls switch to the app-call capture and lose the other side. Both rows are removed, and
  a phone that had one switched on is reset to normal the first time the new version starts. Nothing else changes:
  connecting and Wi-Fi-call recording behave exactly as they did with both switches off (#45, #65).
  <!-- 🧪 VERIFYING (BabApps item 126, not shipped): Settings ▸ Help and about with debug logging on should show only
  the logging switch and the bug-report buttons. Settings search for "mDNS" should find nothing. Unit tests and the
  translation check pass; not yet looked at on a phone. -->

## [2.5.1] — 2026-11-15

### Added

- **The debug report now shows what happened to a recording at the end of a call, even with logging off.** It lists
  how the call was captured, when the library entry was written (and the error if it failed), how long the length
  check took, and any list row whose length took over 2 seconds to read. No names or numbers. Nothing about recording
  changes; this is to find out why a 51-minute call was saved but never showed in the library (#63).
  <!-- 🧪 VERIFYING: after a call, Settings ▸ Debug ▸ send the report: the "USB debugging switched off (always on)"
  section should hold "call:" lines for the capture path and the catalog write. Whether they explain a missing
  long call needs the next report from that kind of call. -->
- **"Having trouble? Send a report" on every setup screen.** The welcome notice, the permissions step and each wizard
  step now carry a link at the bottom, always in view, that sends the same debug and system report as Settings ▸ Debug.
  Until now a setup that never finished could not be reported at all (#40). Pairing now writes each step, with timings
  and what the phone says about Wireless debugging, to the setup journal that is kept from the first launch (and that
  starts writing again whenever the welcome notice, the permissions step or the wizard shows with no recorder
  connected, even if an earlier setup had ended it; it also notes the mode, the Wireless debugging reading, Wi-Fi,
  the ROM build and Shizuku's state on each of those screens, and every mode change and what triggered it). It also
  keeps listening for the pairing service while waiting, so a phone that hides the Wireless debugging switch from apps
  (Android 17 betas) can carry on instead of waiting for nothing.
  <!-- 🧪 VERIFYING: on a fresh install, open the app and check the link under the welcome notice, the permissions
  step and the wizard; tap it and the share sheet should offer the report. On the Pixel 7 (Android 17 QPR3 Beta 3),
  start pairing and share the report: it should show the pairing steps. -->
- **One Donate button in the Support dialog.** It opens a short list with Ko-fi and PayPal, instead of two
  side-by-side buttons. The Settings ▸ About Support row no longer says it only opens Ko-fi.
  <!-- 🧪 VERIFYING: open Support (Home pill or Settings ▸ About), tap Donate; Ko-fi and PayPal should be listed and
  each should open in the browser. -->
- **Keep recordings for 60, 90 or 120 days.** Settings ▸ Cleaning up ▸ Auto-delete now offers these between 30 days and
  Keep forever, for the phone and for Drive. Asked in #78.
  <!-- ✅ VERIFIED 2026-11-09 (maintainer, 2.5.1-rc1 on the OP9): 60 days offered, picked and kept after reopening
  Settings. -->
- **A "Recording started" message for app calls.** Phone calls already showed it; app calls (WhatsApp, Telegram and
  the rest) only said when the recording was saved. It follows the "Show toasts" and vibration settings.
  <!-- ✅ VERIFIED 2026-11-09 (maintainer, 2.5.1-rc1 on the OP9): the toast showed when a WhatsApp call started. -->

- **Star a recording from the list.** Each row has a star under its ⋮ button, and the ⋮ menu has Star / Remove
  star too. Until now a recording could only be starred from its own page. The card keeps its height.
  <!-- ✅ VERIFIED 2026-11-09 (maintainer, 2.5.1-rc2 on the OP9): star and menu work; card height "looks perfect"
  after the rc1 extra bottom space was fixed. -->
- **Stereo recording: each side of a call on its own channel** (#74). Settings ▸ Sound and file names ▸ Channels:
  Mono or Stereo. With Stereo, you and the other person are saved on separate left and right channels instead of
  being mixed together, for people who transcribe each side on their own (one voice per channel, so talking over
  each other loses nothing). Mono stays the default. Files are about twice as large, because each side keeps the quality a mono file gets
  today (Opus at least 48 kbps, AAC at least 64), and on headphones each side plays in one ear. Phone calls, app
  calls and resilient recording; standalone and Shizuku. Where the phone can only record one channel (for example
  over Bluetooth), the call is recorded mono as before. Thanks @jlp9989-sudo for the request.
  <!-- ✅ VERIFIED 2026-11-08 (maintainer, OP9, Shizuku mode): one phone call + one WhatsApp call with Stereo on
  "sounded just fine"; files measured 2-channel with the sides genuinely apart. Back to Mono measured 2026-11-09 on
  2.5.1-rc1 (OP9): two WhatsApp calls, both 1 channel at ~24-29 kbps, log stereo=false encodeCh=1. Headphone
  listening parked by the maintainer. -->

### Fixed

- **Cloud transcription of long calls (over 10 minutes) no longer times out.** A 48-minute call sent to a self-hosted
  Whisper server went up in one request, the server needed longer than the 2-minute wait, and the call was sent again
  from the start. Calls longer than 10 minutes now go up in 5-minute parts, as large files already did. A slow answer
  is now reported as "took too long to answer" instead of "Could not reach" (#79).
  <!-- 🧪 VERIFYING: transcribe a call over 10 minutes with Custom, Groq or OpenRouter; the log should say "in N
  pass(es)" and the transcript should arrive. A call under 10 minutes still goes whole. -->
- **A stuck microphone dot after a call is cleared once Wi-Fi is back.** On a Pixel 8 with Android 17 the microphone
  stayed marked as "in use by Shell" after calls, and CallVault could not clear it because it had no Wi-Fi to restart
  its recorder with. It now restarts the recorder at once when the phone's own adb tcp port is reachable (no Wi-Fi
  needed), and otherwise keeps the check pending and tries again when Wi-Fi joins, Wireless debugging goes on or
  the screen comes on. If a recording's capture ends early, it is also stopped at once instead of at the end of the
  call. The debug report no longer says every shell-user microphone use is CallVault's, and lists the processes
  running as the shell user.
  <!-- 🧪 VERIFYING: with no Wi-Fi, make a call and check the microphone dot stays; then turn Wi-Fi on or wake the screen:
  the dot should go out within a few seconds. The cause of the dot after a normal call on this phone is still open. -->
- **The recorder is brought up once at a time, and no longer kills its own launcher.** When several parts of the app
  asked for the recorder at the same moment (a call, the keep-alive, app start), each ran its own "clear other
  recorders" step, and that step could end the adb shell that had just launched the recorder. They now share one
  bring-up. The debug report also carries always-on lines about who launched the recorder and what the microphone
  and the shell processes looked like at the start of a call and if the capture is cut off (BabApps #95).
  <!-- 🧪 VERIFYING: needs the Pixel 8 report from a cold start (force-stop, then a call): one "daemon launch" line,
  no second "Clearing 1 other recorder process(es)", and whether "In use by Shell" still appears. -->
- **An outgoing Telegram or AyuGram call is no longer split into a ~5-second file and a second file.** While the
  other phone is ringing these apps leave call mode for a few seconds, and CallVault took that for the end of the
  call. A young call in which no call audio was ever heard now waits up to 30 seconds for call mode to return and
  carries on in the same file (the ring is just silence). If it never returns, the recording is dropped quietly: a
  call that never connected. Calls that did connect end as before.
  <!-- 🧪 VERIFYING: needs an outgoing AyuGram or Telegram call on a phone, answered after ringing 6+ seconds: expect ONE
  file; then a call nobody answers: expect no file. Unit-tested only (the timing policy); not run against a real app.
  (BabApps item 107) -->
- **Telegram-app calls (AyuGram, Nekogram) are no longer named "Telegram call".** These apps call their own call
  notification "Telegram call", and CallVault took that as the contact's name. It now skips it and uses the
  person's name from the notification. Other apps are unchanged: a WhatsApp contact called "Telegram support" keeps
  its name. The short files before a real call are a separate matter and not changed here.
  <!-- 🧪 VERIFYING: needs a call in AyuGram (a tester's S25 Ultra, Android 17): the file should carry the contact's name
  instead of "Telegram call". Unit-tested only; the Nekogram package name is not checked on a device. (BabApps item 107) -->
- **A call is no longer cut short when the phone takes the recording away several times in a row, and the notice says
  who stopped.** On a OnePlus with Android 16 the phone cancelled the capture four times in one second right after
  answering; CallVault gave up after three tries and then crashed, losing the rest of the call. It now waits a moment
  between tries, allows five, starts counting again after 10 seconds of good recording, and lets go of the last dead
  capture properly before it stops. When CallVault itself crashed, the notice and the status card now say "CallVault
  stopped during a call" (not "your phone closed CallVault") and show how long the saved part is. The debug report
  also keeps the crash trace and logs where the call audio was routed at each cancellation.
  <!-- 🧪 VERIFYING: test build 2.5.1-cutoff1, needs a real call on the OnePlus CPH2653 (Android 16) that used to lose
  the call: it should record to the end, or at least not crash. Emulator and unit tests only so far. (BabApps item 104) -->
- **An app-call recording is no longer named after the battery ("Charging (59 m until full)").** On some phones the
  system's own screen (System UI) was taken for the app on the call, and its charging notification became the
  contact's name. CallVault now ignores system components that are not calling apps and looks for the real one.
  <!-- 🧪 VERIFYING: needs an app call (WhatsApp/Telegram) on a phone that showed the "Charging…" name; the file should
  carry the contact name or none, never the battery text. Unit-tested only. (BabApps item 103) -->
- **Other apps no longer record silence after a recorded call.** On some phones (seen on a Samsung Galaxy A56 with
  Android 17), voice messages in Telegram, Instagram and other apps came out silent after any phone call until
  CallVault was switched off or the phone restarted. CallVault now lets go of the call's microphone connection
  properly when the call ends, and its debug report no longer blames "another app" for the phone's own voice-assistant
  listener.
  <!-- 🧪 VERIFYING: the tester's A56 (test build 2.5.1-mic1): after a recorded call, send a Telegram voice message;
  it should have sound. OP9 check: after a call, `dumpsys media.audio_flinger` shows no leftover input. No Samsung
  A56 of ours. -->
- **Samsung Wi-Fi Calling calls are recorded with both sides** (#45). On some Samsung phones (seen on a Galaxy Z
  Fold2 with Android 17 / One UI 9), a call over Wi-Fi Calling recorded silence or only your side. CallVault now
  notices such a call in its first seconds and switches to the capture it uses for app calls, which records both
  sides. Ordinary mobile-network calls are recorded as before. If the switch cannot start or the other side is not
  heard, a notification says so. Thanks @Benjamin-67 for the reports and the testing.
  <!-- 🧪 VERIFYING: tester's Fold2 (SM-F976B, A17), build 2.5.0.1-wifi45: 2026-11-08 a Wi-Fi call auto-switched
  0.7 s in, other side heard; WhatsApp unaffected. 2026-11-09 a call with Wi-Fi Calling OFF (bearer=LTE, force
  switch off) stayed IN_CALL throughout and kept the normal capture (17 s recorded). The tester checks both sides
  by ear; no Samsung phone of ours. Debug switch "Force Wi-Fi-call capture route" exists only with logging on. -->

- **The APK installs through more installers.** The release was signed only with the newer APK signature, which some
  installers (SAI / Split APKs Installer, and some file managers) reject: they re-package the file as they install
  it, which breaks the whole-file signature, and with nothing to fall back on the install fails with "no
  certificates". It now also carries the older (v1 / JAR) signature, which signs each file inside the APK and
  survives that re-packaging. Same signing key, so it still updates over any earlier version.
  <!-- 🧪 VERIFYING 2026-11-08: SAI refused the v2-only build ("Signature Scheme v2: digest of contents did not
  verify") because SAI rewrites the APK to 0.apk. First fix queued for 2.5.1. To settle: install this build through
  SAI, which refused the v2-only one. -->
- **Vietnamese: the "Recording started" message no longer says the recording continues.** It used the wording of
  "Recording resumed"; it now says "Đã bắt đầu ghi âm" (recording started).
  <!-- 🧪 VERIFYING: text fix in values-vi/strings.xml. To settle: a Vietnamese speaker starts a recorded call and
  reads the message. -->
- **After updating to 2.5.1, the "What's new" note describes this release** (in all 16 languages) instead of showing
  the 2.5.0 note again.
  <!-- 🧪 VERIFYING: seen on the OnePlus 9 Pro (2.5.1 card, first 6 items readable). To settle: open the app after
  updating and read the note; a native speaker checks their language. -->
- **Merging two calls that were recorded differently now says why in plain words** (for example, one with each
  side on its own channel and one without) instead of showing codec details.
- **With each side on its own channel, the details file (.json) gives the recording's real channel count and
  sample rate**, read from the finished file (a call over Bluetooth can still come out mono). Unchanged otherwise.
- **Debug reports now include the audio codec, bit rate and the new channel setting.**
- **"Save transcript and notes next to the recording" is much lighter on a large library.** With thousands of
  recordings, the first pass listed its own `.md` files as if they were recordings, searched the folder even for
  recordings that had nothing to write, and after being stopped wrote a "Job was cancelled" line for every file,
  which filled the debug report. It now skips its own `.md` files, does not search the folder for recordings with
  nothing to write, and stops quietly when cancelled. Seen on an HONOR phone (Android 16) with about 3,200
  recordings, where calls were missed after updating to 2.5.0.
  <!-- 🧪 VERIFYING: OnePlus 9 Pro and emulator: .md files written, no "Job was cancelled" flood, app stayed alive. The
  link to the missed calls is a likely cause, not proven: the phone's battery manager stopped the app and nothing
  restarted the recorder until it was opened. Test build 2.5.1-sidecar1 sent to the reporter; waiting for feedback.
  Remaining: sidecar files still become catalog rows via Drive sync, and each write still scans the folder: BabApps
  item 6. The reporter's 3,012-recording transcription backlog on battery is a second CPU load (ask about Only while
  charging). -->
- **Transcript and notes files no longer show up as recordings, and writing them is far faster on a big library.**
  Drive sync was adding every `.md` (and `.json` details) file to the recordings list behind the scenes, where
  auto-delete and the Drive check could see them; it no longer does, and the ones already added are removed from the
  list (the files themselves stay in your folder and in Drive). The first pass of "Save transcript and notes next to
  the recording" now looks through the folder once instead of once per recording (about 18 s each on a phone with
  3,000 recordings). Seen on an HONOR phone (Android 16).
  <!-- 🧪 VERIFYING: emulator/unit tests plus a real call on the OnePlus 9 Pro: recordings still sync to Drive and
  appear in the library. To settle it: the reporter's 3,000-recording library on 2.5.1, no .md rows in the list and
  the sidecar pass finishing. BabApps item 6. -->


## [2.5.0] — 2026-11-08

### Added

- **Keep or delete a recording when the call ends.** Settings ▸ Recording ▸ All calls ▸ "When a call ends" ▸ "Ask
  me": after each recorded call (phone or app) you're asked Keep or Delete, by a notification or, if you choose, a
  pop-up over the screen. The pop-up needs "Display over other apps"; CallVault explains it and takes you to the
  setting. The pop-up steps aside during a call and comes back after it. Delete can be undone for a few seconds.
  Until you answer, the recording is not copied to Drive or transcribed automatically; "If I don't answer" keeps it
  or deletes it after 24 hours (a recording you starred, marked, tagged, noted or transcribed is always kept). Also
  offered in setup. Asked in #71.
  <!-- 🧪 VERIFYING: tried by Claude 2026-11-07 on the OP9 (Android 14: phone + WhatsApp calls, Keep, Delete, Undo,
  pop-up, locked phone, two calls, 24-hour rule, permission flows) and the Android 16 emulator (wizard, pop-up in
  the background). Waiting on the maintainer's own use. -->
- **Share a call's recording, transcript and summary together.** Share on any page — Recordings, a recording's
  page, Transcripts, Summaries, the transcript page, and the selection bars — opens the same sheet: tick the
  recording, the transcript and the summary, in any combination. With the recording, the texts go as text files
  named after it; without it, as one message. "Share a part" is unchanged.
  <!-- 🧪 VERIFYING: OP9 2026-11-06 — Recordings row (audio only), Transcripts row (all three → 3 files), Summaries
  row (summary + transcript → one message). Not tried: playback page, selection bars, Drive-only recordings. -->
- **Transcribe again** (#72). A transcript's ⋮ menu, the Transcripts page's selection bar (several at once) and the
  new ⋮ on the transcript page itself can run a transcription again, with a different language or engine. The
  current text stays readable until the new one succeeds; if the new run fails or is stopped, the old one is kept.
  It can also delete a summary written from the old text. The transcript page shows the progress, with Stop.
  Asked by @QBANIN.
  <!-- 🧪 VERIFYING: OP9 2026-11-05 (Groq, custom server, on-phone; Stop; failure keeps the old text); maintainer to try. -->
- **Pull to refresh.** Pull down on the Hub, Recordings, Transcripts or Summaries page to look again. On Recordings
  this also checks the recordings folder: a file put there by hand appears, and one deleted outside the app leaves
  the list.
  <!-- 🧪 VERIFYING: OP9 2026-11-06 (file added + deleted by hand, all four pages); Drive storage untried. -->

- **Bengali (বাংলা).** The app is translated into Bengali, and Bengali can be set as the transcription language.
  <!-- 🧪 VERIFYING: OP9 2026-11-04 (2.5.0-next3): app shown in Bengali; transcription of real Bengali speech untried. -->

- **Your own file-name format.** Settings ▸ Sound and file names ▸ File name template ▸ "Custom": type the format,
  tap a tag ({date}, {contact_name}, …) to add it, and see an example name as you type, as ShizuCallRecorder had.
  The date is required, because CallVault reads it back to sort and merge calls.
  <!-- 🧪 VERIFYING: OP9 2026-11-04 (2.5.0-next3): editor, error, save; no call recorded with a custom name yet. -->

- **Share a part of a recording.** Pick a part of a call on its waveform, listen to it, and share just that as a new
  file — from a recording's ⋮ menu or the new Share button on its page. Optionally with what was said in that part;
  a call that is not transcribed can have just that part transcribed, or the whole call. The clip keeps the call's
  quality and is never added to your recordings.
  <!-- 🧪 VERIFYING: OP9 2026-11-04 (2.5.0-clip6); maintainer to try. Rollback: docs/dev-notes/rollback/share-a-part.md -->

- **Search settings.** A search line at the top of Settings: type a word ("contacts", "WhatsApp", "Wi-Fi") and every
  group with a matching setting opens, showing only those settings; the rest are dimmed.
  <!-- 🧪 VERIFYING: OP9 2026-11-03 (2.4.9-search1); maintainer to try.
       2026-11-07: the file-name presets were not searchable ("honor" found nothing); now indexed. OP9: "honor" →
       Sound and file names, 1 match. ✅ VERIFIED 2026-11-08 by the maintainer (preset search only). -->

- **Which SIM each call used** (opt-in). Settings ▸ Sound and file names ▸ "Show which SIM each call used": phone
  calls show the name you gave the SIM, or SIM 1 / SIM 2, in the list, on the playback screen and in the details file.
  Idea from @slman890's fork.
  <!-- 🧪 VERIFYING: unit tests only (2026-11-03); needs a dual-SIM phone. -->
- **Call history.** Recordings now has a "Recordings | Call history" switch: every call in your phone's call log,
  newest first, showing which were recorded and how (phone call or the app's name) and playing them from the row.
  Calls that were not recorded, missed or declined are listed too. Filters: All, Recorded, Not recorded, Missed.
  App calls appear only when CallVault recorded them, because Android does not log them.
  <!-- 🧪 VERIFYING: look approved on the OP9 2026-11-03 (fake call-log rows); everyday use pending. -->

### Fixed

- **Switching debug logging on no longer deletes the log you already have.** Turning the switch off and on again
  before sharing silently threw away everything captured so far, including the problem you were trying to report.
  Only "Delete logs" deletes now, and the log marks where each new session starts.
  <!-- 🧪 VERIFYING 2026-11-08: unit tests only. Seen in a report from a tester (S24 Ultra) that started 3 minutes
  before export although logging had been on earlier. To settle: with logging on, use the app, switch logging off
  and on, and check the log viewer still shows the earlier lines. -->

- **Debug logs no longer show names from imported files or typed-in file names.** An imported mp3, wav, opus or aac
  file kept the person's name from its file name in the debug log, and so did a typed-in file name with spaces or
  hyphens around the date. A contact name with a bracket, comma or apostrophe ("Mom (work)") was only half hidden.
  <!-- 🧪 VERIFYING 2026-11-08: unit tests only (found while triaging CodeQL #20-#22). To settle: import an mp3 named
  after a person and set a typed-in name like "{contact_name} - {date}", record a call, then check the exported
  report shows [C:…] instead of the names. -->

- **Shizuku mode no longer repeats a pointless repair.** When a system permission that only the built-in mode needs
  was missing, every return to the app started a 12-second attempt to restore it over a connection Shizuku mode
  doesn't have. Seen on a Samsung S24 Ultra with Android 17.
  <!-- 🧪 VERIFYING: reproduced and fixed on the OP9 (Shizuku mode, Wireless debugging on) 2026-11-07; whether it was
  the reporter's "slowness" is unknown. -->
- **The microphone no longer stays on after some calls in Shizuku mode.** When Android leaves the recorder holding the
  microphone after a call, CallVault now restarts its recorder in Shizuku mode too, as it already did in the built-in
  mode; until now you had to stop and start CallVault yourself.
  <!-- 🧪 VERIFYING: see the next entry (same OP9 test); a real stuck microphone not yet seen clearing. -->
- **No more crash when CallVault restarts its Shizuku recorder.** Restarting it (after an update, or for the fix above)
  could crash the app in Shizuku's own code.
  <!-- 🧪 VERIFYING 2026-11-07 on the OP9 (Shizuku): the restart ran after a call with a simulated held microphone, no
  crash, recorder back in ~2 s; the update path ran with no crash. A real stuck microphone (a tester) not yet seen
  clearing. -->

- **Tapping beside a page title no longer opens a setting.** In Settings (and on any page with a title bar), a tap on
  the empty space next to the title reached the row scrolled underneath, opening its ⓘ or changing a setting.
  <!-- ✅ VERIFIED 2026-11-07: maintainer confirmed on the OP9 (Settings panel). -->

- **Honor phones pausing CallVault during a call.** Some Honor phones (MagicOS, Android 17) pause the app while the
  screen is dark in a call, which lost one call and cut another short. On a phone seen doing this, the recorder
  process now records the call by itself. Resilient recording on Honor also starts again (#53).
  <!-- ✅ VERIFIED 2026-11-06 in the field: the BVL-N59 reporter (test build 2.4.9-usbprobe3), 8 calls through 140 app pauses.
       ❌ NOT WORKING 2026-11-07 (same reporter, still on usbprobe3): a call on 2026-11-06 20:12 saved as 0:00 / 1 KB — the
       app was paused before the call, woken at the call, paused again 4 s in. Two more near-silent files 2026-11-07
       (10:13, 13:33). Cause unknown; waiting for his report with debug logging on. The ✅ above no longer holds. -->
- **Pages that showed old information until the app was reopened.** Transcripts, Summaries and the Hub counts no
  longer stay empty when opened before the first transcription, and the Shizuku status, USB mode and calling-app
  list in Settings update when you come back to the app.
  <!-- 🧪 VERIFYING: unit tests; OP9 2026-11-06 for the pages. -->
- **Debug reports say more about the phone.** They now always include when USB debugging was switched off and the
  recorder's up/down history, plus a "Phone power" section (battery exemption, power saving, how often the phone
  paused CallVault).
  <!-- 🧪 VERIFYING: seen in the Honor reporters' reports 2026-11-05/06. -->
- **Recordings deleted when the Drive folder was the recordings folder.** With "Google Drive only" and the same phone
  folder chosen for both, each recording was deleted right after it was saved. CallVault now refuses that folder
  choice, warns anyone already set up this way, and never deletes a recording whose "Drive copy" is itself.
  <!-- 🧪 VERIFYING: reproduced + fixed on the OP9 2026-11-04 (merge with Drive folder = Recordings, 2.5.0-drive2); the Xiaomi reporter to confirm. -->

- **Phones that switch USB debugging off by themselves.** Honor (and Huawei) turn USB debugging off when the phone is
  unplugged unless "Allow ADB debugging in 'Charge only' mode" is on; some Samsung phones do it too. Away from Wi-Fi
  recording then stayed down until the user noticed. CallVault now switches it back on itself when the screen is off
  or locked, and otherwise offers a "Turn USB debugging on" button on its notification (on Honor/Huawei the button
  also turns on the charge-only option). Each time it happens is kept in the debug report, with what the phone logged.
  <!-- 🧪 VERIFYING: OP9 2026-11-04, root-simulated off, back in 1.8 s with no Wi-Fi; test build 2.4.9-usbprobe1 for
  the Honor BVL-N59 reporter. Rollback: docs/dev-notes/rollback/usb-debugging-restore.md -->

- **Clearer setting names.** Nineteen settings were renamed to say what they do — for example "Skip ignored contacts
  on app calls" (was "Also skip ignored contacts"), "Record app calls" (was "Record VoIP calls"), "Keep recording off
  Wi-Fi", "Scheduled" transcription. The two look-alike Wireless debugging switches are now one choice: Only when
  needed, Keep on, or Keep on even if I switch it off.
  <!-- 🧪 VERIFYING: OP9 2026-11-03 (2.4.9-names1); translations unreviewed. -->
- **Auto-delete keeps starred recordings.** It deleted them once they were old enough, although the space-limit
  setting beside it says starred recordings are never deleted.
  <!-- 🧪 VERIFYING: unit test (2026-11-03). -->

- **Switching to Drive starts the upload schedule at once.** Choosing "Device + Google Drive" or "Google Drive only"
  with a daily or weekly schedule queued no copy until the app was restarted or a call came in.
  <!-- 🧪 VERIFYING: unit test only (2026-11-03). -->
- **Recordings deleted in Drive leave the list.** A recording you delete for good in Google Drive no longer stays
  in CallVault's list pointing at nothing; if the phone still has its copy, only the Drive copy is dropped.
  Recordings in Drive's Bin still count as there until the Bin is emptied.
  <!-- 🧪 VERIFYING: unit tests; OP9 check ran (Bin = still present). Needs a forever-deleted Drive file. -->
- **Outgoing calls placed through a call redirection app keep the number you dialled.** With Google Voice (or
  another call redirection app) set to route calls from the phone app, Android reports a proxy number for the call.
  CallVault now takes the dialled number from the outgoing-call broadcast, so the recording rules, the notification
  and the file name use it. If that is not available, the file is renamed from the call log once the call ends.
  Uses the "process outgoing calls" permission, asked once and granted without a dialog when the call log is
  already allowed. Thanks @borng (#76).
  <!-- 🧪 VERIFYING: OP9 (Android 14) 2026-11-07 trial build: permission granted silently; normal outgoing call keeps
       its name and saves 0.5 s after hang-up; permission revoked = no rename, no delay; Honor preset still renames
       to the call-log second. Honor phone not tried with the shared call-log read (commit f1230bdf).
       Contributor's test: Pixel 10 Pro Fold 2026-11-07, Google Voice "Calls started from this device's phone app: use
       your Google Voice number", side-by-side debug build (cannot record): NEW_OUTGOING_CALL came 0.7 s before
       OFFHOOK and the session took the dialled number (call log …9120) over the proxy (…8329, which 2.4.9 named the
       file after). The after-call rename is unit-tested only.
       Maintainer to confirm. -->
- **The Honor / Huawei file-name preset points to the right settings.** Its directions still used the section names
  from before 2.4.9; they now say Save and sync ▸ Recording folder and Sound and file names ▸ Audio codec.
  <!-- ✅ VERIFIED 2026-11-08 by the maintainer on the OP9 (preset directions + "honor" search). -->

- **"A call was not recorded" says when CallVault had been force-stopped.** A force-stopped app hears no calls
  until it is opened again. On Android 15 and newer the card now says so, and points at the phone's battery
  settings. The debug report also lists Android's own record of when CallVault stopped and started, and why. (#71)
  <!-- 🧪 VERIFYING: Android 16 emulator 2026-11-08: after `am force-stop` + reopening, the report lists the exit as
       USER_REQUESTED "[FORCE STOP] …" and the restart as AFTER FORCE-STOP, and BootReceiver logged "Boot completed"
       with no reboot (the #71 tell). Starts from an earlier boot print as "earlier boot" (first build gave them
       made-up times; fixed). The card sentence itself was not seen: the emulator has no working setup for a
       missed-call sweep. Needs a real Android 15+ phone that force-stops it. -->
- **The "call in progress" notification no longer stays after the call on some Android 17 phones.** CallVault now
  puts "Ready to record calls" back in a way those phones accept. (#73)
  <!-- 🧪 VERIFYING: unit tests; OP9 (Android 14) calls still end clean, but the new path never ran there. Test build
       v2.4.9-notice73 is with the reporter (Pixel 10 Pro XL, Android 17); no answer yet. -->
- **Shizuku mode: the "Ready to record calls" notification no longer talks about Wireless debugging.** It said
  Wireless debugging had to stay on and that CallVault would switch it off, which is only true in standalone
  mode. (#71)
  <!-- 🧪 VERIFYING: code gate on the mode only; OP9 (Shizuku, USB debugging on) shows the plain text, which it
       would have shown anyway. -->
- **Share and Save from the log viewer.** The viewer had no way to send the log, so people sent screenshots. (#71)
  <!-- 🧪 VERIFYING: Android 16 emulator 2026-11-08: Share and Save shown in the viewer; Save wrote the report. -->
- **The debug report's Shizuku section lists what is really unavailable.** It still said VoIP, resilient
  recording and speaker turns did not work in Shizuku mode; only offline recording doesn't.
  <!-- 🧪 VERIFYING: built. -->
## [2.4.9] — 2026-11-03

### Added

- **Recording without Wi-Fi on phones whose adbd already listens on the network port.** A few phones (some TV,
  OEM and developer builds) keep their debugging port open from boot. When the usual connection fails,
  CallVault now uses such a port when the phone's own settings name it, with no Wi-Fi or Wireless debugging —
  only once CallVault has been paired. On other phones nothing changes.
  <!-- 🧪 VERIFYING: built 2026-10-31 on feat/open-adb-port-probe; unit tests only, untested on a phone. None of
       our phones opens this port by itself; to settle: a phone/emulator with persist.adb.tcp.port set (or a
       Shizuku TCP-mode listener in built-in mode), Wi-Fi off, and a call that records. -->
- **Never turn Wireless debugging off** (#30). A new switch in Settings → Connection, built-in mode only. With
  it on, CallVault never switches Wireless debugging off; it may still switch it on when the recorder needs
  it, and the debugging port stays open on your Wi-Fi. A line under the switch now says when CallVault is
  leaving Wireless debugging on, because of this switch or because you turned it on yourself. Asked by
  @mirror176.
  <!-- 🧪 VERIFYING: OP9 2026-10-31 (Claude-run, 2.4.8-wd30, built-in mode): off → CallVault turned WD on for
       the recorder start and off again; on → after a recorder restart WD stayed on, log "Leaving Wireless
       debugging on … 'Never turn it off' is on", and the line under the row showed. Greyed in Shizuku mode.
       Maintainer to confirm. -->
- **Your own transcription server can use http://** (#67). In Settings → Where to transcribe → Custom, an
  address starting with http:// is now accepted, for a server on your own network or behind a VPN. The audio
  and key travel unencrypted to it, so use https for anything on the open internet. Asked by @QBANIN.
  <!-- 🧪 VERIFYING: OP9 2026-11-01 (Claude-run, 2.4.8-next5): an http:// stand-in server on the LAN, Test OK, one call
       transcribed through it. Not tried with a real model server; maintainer to confirm. -->
- **Credit to ShizuCallRecorder** (#66). The welcome screen now says CallVault is a fork of ShizuCallRecorder,
  with a link and its author's copyright, and the support dialog names the original project. Raised by @kitsumed.
  <!-- 🧪 VERIFYING: unit tests + checkTranslations only (2026-11-01). To settle: open Settings → Support
       development, and see the welcome screen on a fresh install. -->
- **Urdu can be pinned as a transcription language.** Pick it in Settings → Transcription → Language, or in
  the per-call language question. Summaries of Urdu calls are written in Urdu.
  <!-- 🧪 VERIFYING: unit tests and build only (2.4.8-urdu); nothing seen on a phone. Maintainer to pin Urdu,
       transcribe a real Urdu call (local model and, if set up, Groq) and check the transcript is in Urdu
       script and the summary is in Urdu. -->

- **Type to find a language in the language list.** The language list (Settings, setup, and "Which
  language?" before a transcription or import) now opens with a search box. Type a language's name in the
  app's language, in English or in the language itself (עברית, Ελληνικά, Español), or its code; the × clears it.
  <!-- 🧪 VERIFYING: unit tests + release build only, not yet run on a phone. Maintainer to check on a
       phone: open each of the three lists, type, clear with ×; keyboard does not cover the list; Arabic or
       Persian UI shows the × on the left; TalkBack reads the box and "Clear search, button". -->

### Changed

- **A stuck connection no longer blocks recording forever.** When one attempt to reach the recorder got stuck,
  every later attempt — including the one starting a recording — used to wait behind it with no end. They now
  give up after a minute and try again, and the off-Wi-Fi retry window really is 12 seconds.
  <!-- 🧪 VERIFYING: built 2026-10-31 on fix/adb-connect-leftovers; unit tests only, untested on a phone.
       Maintainer to confirm: a normal day of calls with no missed recording and no "connect lock" log line. -->
- **Long calls are transcribed too.** The 60-minute limit is gone: long calls are no longer skipped, whether
  you tap Transcribe, they are transcribed automatically after the call or overnight, or you import them.
  When you start one of 30 minutes or more on the phone, the confirmation says how long it will take — about
  1.5× the call's length. With a cloud service there is no warning; it takes seconds.
  <!-- 🧪 VERIFYING: OP9 2026-10-31 (Claude-run, 2.4.8-long1): a 50-min call with the local model showed "This
       call is 50 min … about 1.6× as long — about 1 h 20 min" (measured speed) instead of being refused.
       Not yet: "Don't ask again" ticked, Groq, an automatic >60-min run. -->
  If automatic transcription is on, older calls over an hour that were skipped before are transcribed on the next
  automatic run, which can keep the phone busy for a while.

### Removed

- **The classic Settings view.** Settings now always opens the per-page layout, the default since 2.4.7, and the
  "Switch to the classic view" card is gone. Nothing moves and no setting changes: the old Experimental switches
  are under **Connection** (Wireless debugging, USB, offline and resilient recording, pairing) and **Recording**
  (app calls).
  <!-- 🧪 VERIFYING: branch chore/remove-classic-settings, 2026-10-31 — unit tests + release build only; not seen
       on a phone. Maintainer to open Settings from the main screen and each page and confirm every group is
       there. Rollback: docs/dev-notes/rollback/classic-settings-removal.md. -->

### Fixed

- **A file the phone cannot decode no longer hangs.** If reading a recording's audio stops making progress for
  two minutes, CallVault gives up on it: the transcription shows as failed, the waveform stays blank, and an
  import says the file cannot be read. Slow phones and long calls are not affected. Idea from @slman890's fork.
  <!-- 🧪 VERIFYING: built 2026-10-31 on fix/decode-time-limit (2.4.8-decode); JVM tests of the stall rule only.
       Not seen on a phone; no truly stalling file tested. Maintainer: confirm a long call still transcribes. -->

- **Less echo on app calls on phones whose mic picks up the earpiece.** On some phones the other person was
  recorded twice, a fraction of a second apart, which sounds like an echo. CallVault now finds that delay
  during the call and lines the two up. The echo can still be heard for the first few seconds of a call. Also
  reported in #69 (Realme GT 7).
  <!-- ✅ VERIFIED 2026-11-02 on one OnePlus CPH2747 (A17, Shizuku), via the maintainer. Other phones untested. -->
- **Telegram calls no longer stop recording after a few seconds.** Telegram briefly leaves call mode while a
  call connects, and CallVault took that as the call ending. Every other Telegram call was cut short.
  <!-- ✅ VERIFIED 2026-11-02 on the same OnePlus CPH2747. -->
- **Telegram recordings carry the Telegram name and icon.** Telegram is identified a few seconds into the call
  now, instead of the recording going out unnamed.
  <!-- ✅ VERIFIED 2026-11-02 on the same OnePlus CPH2747. The two-lookup check before discarding a
       switched-off app (82465bc7) is 🧪 VERIFYING. -->
- **An app call that ends before the recording starts leaves nothing behind** (#68). It used to leave a
  sub-second file and a wrong "the other app blocks capture" warning. Reported by @ofirmgr.
  <!-- 🧪 VERIFYING: unit tests only (2026-11-02). To settle: the reporter's POCO X5 Pro over a few days. -->
- **App icons show for a messenger installed while CallVault is running.** Such a call showed a grey
  placeholder until CallVault was restarted.
  <!-- 🧪 VERIFYING: built 2026-11-02 (e8b19172). On the OP9 the restart confirmed the cause; the 30 s retry
       itself is not yet seen. To settle: install a messenger, call with it, open the list without restarting. -->
- **The debug log no longer reports microphones as "still open" after phone calls** (#69). Every normal call
  added a false entry; the microphone itself was always released.
  <!-- 🧪 VERIFYING: OP9 2026-11-03 (2.4.8-next8), one carrier call logged "no capture left open". -->
- **Recording is ready seconds after an update in Shizuku mode.** Sometimes the recorder stayed down for about a
  minute after CallVault updated, and a call in that minute was not recorded.
  <!-- 🧪 VERIFYING: OP9 2026-11-03, 2.4.8-next9: 6 of 6 install-overs ready in ~2 s (before: 1 of 4 down 62 s).
       Maintainer to confirm on a real update. -->
- **The notification says "Ready" as soon as the recorder is.** After an update it could say "Call recorder
  starting up…" for a minute while calls were already being recorded.
  <!-- 🧪 VERIFYING: OP9 2026-11-03, 2.4.8-next9: "Ready" within ~1 s of the recorder connecting, 6 of 6. -->
- **No false "USB is in data mode" warning on Honor.** On a Honor phone set to Charging only, the warning came
  back minutes after the fix button cleared it: CallVault read Honor's own USB default instead of the setting.
  <!-- 🧪 VERIFYING: unit tests only (2026-11-03). To settle: the Honor BVL-N49 reporter, a day without the warning. -->
- **Scheduled Drive copies finish, newest first.** The daily or weekly copy was stopped by Android after about ten
  minutes, so a large backlog never finished and the "not reaching Drive" warning came up. It now shows "Copying
  recordings to Drive · N of M copied" while it runs, uploads the newest calls first, and "Stop for now" stops it
  between files; the next scheduled run copies the rest along with new calls. A file reaching Drive is always
  recorded as copied, even if the copy is stopped right then.
  <!-- 🧪 VERIFYING: OP9 2026-11-03, real Google Drive (2.4.9-drive1): 19 copied newest first with the counter; 80-file run stopped after 32 of 80 between files (Stop signal sent as root: the button exists but sat below the fold of a crowded shade); next run copied exactly the remaining 48 + 1 new; Drive then held all 100, no .cvpart. To settle: a tester (Honor BVL-N49) a cycle without the warning. -->

## [2.4.8] — 2026-10-31

### Added

- **Transcribe with your own key** (#48). Settings → Where to transcribe: keep transcribing on the phone, or
  send the call audio to Groq (recommended), OpenRouter or any OpenAI-compatible server with your own key,
  which is much faster. A Test button checks the key. The first time you pick a service it asks before
  anything is sent; calls go over Wi-Fi only unless you allow mobile data. The key is stored encrypted, and
  is never in the settings export or the logs. Summaries stay on the phone.
  <!-- 🧪 VERIFYING: Groq run on the OP9 2026-10-29 with the maintainer's key (Test button, Hebrew 9.4-min call
       in 3.9 s, real two-phone call with speaker labels). OpenRouter, Custom, the remux path and the WAV
       fallback not run live. docs/dev-notes/2026-10-29-issue-48-byok-transcription.md -->
- **Play from the Recordings list.** The play button on a recording plays it right there and turns into
  pause; a thin bar under the card shows where you are and lets you drag to any point. The card itself still
  opens the recording. Playback stops when you leave the list. Requested by a user.
  <!-- ✅ VERIFIED 2026-10-26 (maintainer, OP9: "ok it works", then "ok looks good" after the plain-card
       revision). docs/dev-notes/2026-10-26-play-from-list.md -->
- **A smaller way to import on the Transcripts page.** The import card is gone; an Import button sits in
  the corner and asks one short question when tapped: keep the audio, or keep only the transcript.
  <!-- 🧪 VERIFYING: OP9 2026-10-31 (Claude-run, 2.4.7-fab1): button at rest, sheet with both choices,
       "Transcript only" opened the file picker. An actual import through it not run. -->
- **Move between calls while reading a transcript** (#27). Two cards under the transcript name the call
  before and after it in the list you came from, in that list's order; tap one to open it. A "Follow
  playback" switch keeps the playing line lit and in view, or, turned off, leaves the text still while you
  read. Turning the phone no longer jumps the text back to the playing line. Suggested by @mirror176.
  <!-- 🧪 VERIFYING: OP9 2026-10-31 (Claude-run, 2.4.7-t27b): cards on the Recordings sheet and the
       Transcripts page, Next opened the next call and stopped the audio, follow on = lit + followed, off =
       no light and no scroll. Rotation not checked. Maintainer to confirm. -->
- **Download models on mobile data.** Tapping Download (or Resume/Retry) for a speech model or the
  summariser while on mobile data now asks: wait for Wi-Fi, or download now on mobile data. On Wi-Fi nothing
  changes. The setup wizard asks the same way. Before, downloads silently waited for Wi-Fi.
  <!-- 🧪 VERIFYING: run on the OP9 2026-10-31 (Claude-run): Wi-Fi off on real LTE → Download the summariser →
       "You're not on Wi-Fi, this model is 2.6 GB" dialog; Wait for Wi-Fi → "Waiting for Wi-Fi", nothing
       written; Wi-Fi back on → download started by itself and finished. On Wi-Fi no dialog. Maintainer to confirm. -->
- **Persian-tuned speech model** (#55). With the transcription language set to Persian, the model list
  offers "Persian-tuned", a version of the Best quality model trained on Persian speech by givia (CC BY 4.0).
  Optional, 574 MB. Suggested by shabgardetanha.
  <!-- 🧪 VERIFYING: OP9 2026-10-31 (Claude-run): offered only with Persian set, downloaded, size + sha256 match the
       pin; a 64 s two-sided synthetic Persian dialogue (edge-tts, no real call) transcribed near word-perfect,
       both speakers right, 1.39x real time. Still not tested on real calls (maintainer's call). One outside user
       found it ~3x slower with temperature fallback on, which CallVault keeps on.
       docs/dev-notes/2026-10-29-issue-55-persian-model.md -->

### Changed

- **Better with TalkBack** (#61). Switch, radio and checkbox rows read as one control with their state;
  fold-open headers say "Expanded" or "Collapsed"; the playback waveform and transcript scrubber read
  "Playback position, 1:12 of 4:23" and can be moved with TalkBack's adjust gestures; the remove × on tags is
  bigger and announced as a button. Thanks to @AbdulAziz-Hatem for the audit.
  <!-- 🧪 VERIFYING: TalkBack 17.1 pass on the OP9 2026-10-31 (Claude-run, speech read from TalkBack's log). OK:
       switch rows ("On. Record phone calls. Switch"), radio rows ("Selected. On this phone… Radio button,
       1 of 4"), tag × ("Remove tag. Button"), transcript-sheet bar. Two faults found and fixed (c525a946,
       ed6f4550): headers said the state twice; the waveform and list bars could not be focused. Re-checked
       on 2.4.7-a11y1: fixed. A focused bar also read the time every second while playing; now 30 s steps,
       exact when paused (2.4.7-a11y2, re-checked on the OP9). -->
- **vivo and iQOO: honest about app calls.** vivo's "In-app call recording" option, which lets the other
  person's voice be recorded in app calls, exists only on China-market vivo/iQOO firmware. On overseas phones
  CallVault's message after a one-sided app call now says it cannot be enabled, instead of pointing to a
  setting the phone does not have. SUPPORT.md updated. (#64)
  <!-- 📐 CALCULATED from firmware code + public getprop dumps, not device-confirmed. Unknown: whether a normal
       app can read persist.vivo.audio.feature.voip_bbkrecord.enable on a real vivo; if not, the old message
       shows. docs/dev-notes/2026-09-30-vivo-in-app-call-recording-toggle.md -->
- **Arabic translation polished.** Thanks to @AbdulAziz-Hatem (#59).
  <!-- 🧪 merged fbc691ba; 43 broken placeholders repaired before merge (143afe43). Close PR #59 at release. -->

### Fixed

- **Phones that never announce Wireless debugging's connect address (seen on a Realme GT 7) can now connect:
  CallVault finds the port itself** (#65). It tries the port that worked last time, then the usual
  announcement, then searches the phone's own local ports (a few seconds, at most once per Wireless-debugging
  session). Nothing to type.
  <!-- ✅ VERIFIED 2026-10-29 by the #65 reporter on a Realme GT 7 (pre-release v2.4.7-fix65): "Ready to record"
       and a real outgoing call recorded. Emulator-proven before that.
       docs/dev-notes/2026-10-29-issue-65-connect-port-fallback.md -->
- **Long calls get their waveform** (#63). Drawing the waveform of a long call takes a few minutes; it was
  stopped when you left the recording, and calls over 15 minutes were never drawn ahead of time. It now runs
  in the background until it finishes, and the bars appear as soon as they are ready.
  <!-- 🧪 VERIFYING: OP9, 45:00 Opus file drawn in the background and shown on open (2026-10-28); 2026-10-31 a real
       57:45 call from the OP12, imported on the OP9, drew its waveform after transcription. docs/dev-notes/2026-10-28-issue-63-long-call-waveform.md -->
- **Long calls could not be transcribed or imported.** Each 5-minute piece of a long recording reserved
  memory for the whole call, so calls of around 45–50 minutes or more ran out of memory: transcription
  failed, the waveform never appeared and imports were refused as unreadable. Reported by @AbdulAziz-Hatem (#63).
  <!-- 🧪 VERIFYING: reproduced on the OP9 2026-10-29 — official 2.4.7 tried a 587 MB allocation on a 50-min
       two-sided file and refused the import; the fixed build imports and reads it at ~80 MB heap (9a650b71).
       2026-10-31: a real 57:45 call from the OP12 imported and transcribed on the OP9 (Hebrew, Best quality):
       1373 lines to 57.7 min, 92 min work (1.6x), Java heap ~60-80 MB, no OOM. -->
- **Importing a model with a paused download** (#60). A paused download no longer blocks importing the same
  model from a file, and a paused download can now be discarded.
  <!-- 🧪 VERIFYING: emulator only (8a2c2bc2). docs/dev-notes/2026-10-26-issue-60-paused-download-blocks-import.md -->

<!-- NOT user-facing: the #53 log-only app-call end probe (3af62f8d, VoipEndProbe + endprobe[...] log lines
     every 5 s during app calls) SHIPS in the next release — maintainer decided 2026-10-31 to keep it for more
     logs from Honor/other users. Reads AudioManager only, no shell commands, decides nothing. -->

## [2.4.7] — 2026-10-25

### Added

- **A new Settings layout.** It is the default now; a card at the top of Settings, "Switch to the classic
  view", goes back to the old one, and the same card ("Try the new Settings layout") returns. Each page's settings icon then opens only that page's settings,
  in groups named for what you want to do: Recording (phone calls, app calls and settings for both), Calls to
  skip, Sound and file names, Save and sync, Cleaning up and Connection on Recordings; Model and language and
  When to transcribe on Transcripts; Summaries on Summaries; and everything, plus App and Help and about, from
  the main screen. Each group shows a one-line summary of its state, and explanations sit behind an ⓘ
  instead of filling the screen. The Experimental section is gone from it: its switches moved to where they
  belong. The classic layout is unchanged and still there; no setting moved or was reset, and anyone who
  already picked a layout keeps it.
  <!-- ✅ VERIFIED 2026-10-21 (maintainer, on the OP9: "it looks good", after rounds 2-4). Made the default
       2026-10-21 (feat/new-settings-default). Classic screen pixel-checked unchanged on the OP9 at every
       round except the new switch card. docs/dev-notes/2026-10-20-settings-per-page-plan.md -->
- **Approve new Wi-Fi networks automatically** (opt-in, built-in mode). When the phone joins a Wi-Fi network,
  CallVault answers Android's "Allow wireless debugging on this network?" itself, through its recorder, so
  recording does not wait for a tap. Off by default; Settings ▸ General ▸ Experimental (new layout:
  Recordings ▸ Connection). Requested by a user.
  <!-- ✅ VERIFIED 2026-10-21 (maintainer): OP9 moved to an untrusted hotspot, no prompt, recorder approved it.
       Still 🧪: a recorder restart on the new network; Android 17. docs/dev-notes/2026-10-21-auto-approve-new-wifi-network.md -->
- **Changing Wi-Fi networks no longer reads as you switching Wireless debugging off.** Moving straight from
  one network to another, Android switches it off itself; CallVault took that for your choice and stopped
  switching it back on, so recording could stay paused until you opened the app.
  <!-- 🧪 VERIFYING: one run on the OP9, 2026-10-21 (home Wi-Fi → hotspot), reclassified 3 s after the switch-off. -->
- **App calls record in Shizuku mode too** (Android 14 and newer). The Shizuku-hosted recorder now
  presents itself as the shell, as CallVault's own recorder does, so Android lets it capture both sides.
  <!-- ✅ VERIFIED 2026-10-19 (maintainer): WhatsApp call OP9→OP12 in Shizuku mode "recorded properly";
       dumpsys confirms the Shizuku host (pid of :recorder) registered the policy and held both records as
       com.android.shell. Open: 7 near-side mic re-takes in 14 s on the OP9. Carrier calls in Shizuku mode
       now use direct capture instead of scrcpy — ✅ VERIFIED 2026-10-19 (maintainer, "working just fine"):
       outgoing call on the OP9, VOICE_CALL record as com.android.shell started 144 ms after the file's
       timestamp (scrcpy needs ~2 s), 9.6 s file with speech throughout. -->
- **Resilient recording and speaker names work in Shizuku mode too.** Nothing capture-related differs
  between the modes any more; only recording away from Wi-Fi still needs CallVault's own recorder.
  <!-- ✅ VERIFIED 2026-10-19 (OP9, maintainer-run call, Shizuku mode): the Shizuku recorder was killed 9 s
       into a 31 s phone call and the file still runs to the end; the details .json carries speaker turns
       for both sides across the whole call, including after the kill. -->
- **Phone calls in Shizuku mode start recording faster.** They now record directly instead of through
  scrcpy, which took about two seconds to spin up and could lose the start of a short call.
- **Persian transcription.** Persian (`fa`) can be pinned as a transcription language, and a phone set to
  Persian pins it by default. Every language the app is translated into can now be pinned. (#55)
  <!-- 🧪 VERIFYING — unit tests green; needs a real Persian call transcribed and summarised. -->
- **Hide Recordings.** A setting that keeps your recordings out of music players, galleries and other
  media apps, by adding a hidden `.nomedia` file to the recordings folder. Recordings keep their names and
  still sync; file managers still show them. Turning it off removes the file only if CallVault added it.
  <!-- 🧪 VERIFYING — on the OP9 2026-10-19 (Claude-run): on → media index lists 0 of the folder's 11
       recordings; off → marker removed, 11 listed again; on → 0. Needs the maintainer's own look in a
       music/gallery app. First on-device run crashed (null Context to MediaScannerConnection) — fixed. -->

- **Skip ignored contacts on app calls too.** A new switch under app calls applies your ignored-contacts
  list to WhatsApp, Signal and Telegram calls, matching the name or number the app shows for the call —
  exactly, never partly. Off by default. If the name only appears a few seconds into the call, the
  recording is stopped and discarded before it ever reaches your folder or Drive. Pressing Record yourself
  still records. (#51)
  <!-- ✅ VERIFIED 2026-10-19 (maintainer's WhatsApp call OP12↔OP9, contact on the incoming ignore list):
       name resolved 0.27 s in → "caller is on the ignore list" → nothing recorded (dumpsys: only WhatsApp's
       own mic). The late-name stop-and-discard path is unit-reasoned only — not exercised on a phone. -->

- **Honor / Huawei phone app file names.** A new file-name format, "Honor / Huawei phone app", names
  recordings the way Honor's own recorder does (`name@number_yyyyMMddHHmmss`), so the phone app on Honor
  (and probably Huawei) can show a play button on the call in its history. Picking it shows the folder to
  use (`Sounds/CallRecord`), that the format must be AAC, and which of those are still to change. The time
  in the name is the call-log time of the call, and contact names are cleaned of characters that phone app
  cannot match. (#56)
  <!-- 🧪 VERIFYING — reporter's hand-renamed file played from Honor's call log (REA-NX9, 2026-10-20).
       On the OP9 2026-10-20 (Claude over adb): the stamp equals the call-log time (ring start 16:26:38,
       answered 16:27:02). Needs the reporter to see the play button on a release build, with AAC. -->

- **Ukrainian.** The app is translated into Ukrainian, and Ukrainian can be pinned as a transcription
  language; a Ukrainian summary is no longer mistaken for Russian. Translation by Vas Vakhulenko
  (@kabasik007).
  <!-- 🧪 VERIFYING — checkTranslations + unit tests; seen on the OP9 2026-10-20. Needs a native speaker
       and a real Ukrainian call transcribed and summarised. -->

- **Import and back up models.** Use a model file you already have instead of downloading it, and save a
  copy before a reinstall. A notification shows while a model is being copied. (#58)
  <!-- 🧪 VERIFYING — unit tests + emulator run 2026-10-23 (Small model: import, wrong file, other model,
       back up, import in setup after pm clear, cancel). The foreground notification and the newer-failure
       rule were added after that run and are unit-tested / unrun. Needs one real Gemma import and one
       backup on a phone. docs/dev-notes/2026-10-23-model-import-backup.md -->

### Changed

- **Simpler setup** — each setup screen is now one line per option with an ⓘ for details, like Settings.
  The models step offers Import next to Download. Allowing CallVault in Shizuku now updates the setup
  screen at once, and the setup and welcome screens no longer run under the status bar.
  <!-- ✅ VERIFIED 2026-10-25 (maintainer): look approved from the before/after page 2026-10-24; a real call
       to the OP9 recorded properly after setup. Claude ran standalone + Shizuku setup on the OP9 2026-10-24.
       Still 🧪: the "Developer options off" line (unseeable over adb, unit-tested) and the Shizuku row in
       Settings. docs/dev-notes/2026-10-23-onboarding-revamp.md -->

### Fixed

- **App calls record on Honor phones with MagicOS 11** (Android 17). Honor's ROM refused to start any
  recording in a process with no app attached, which is how CallVault's recorder runs, so WhatsApp and other
  app calls started and then saved nothing. CallVault now gives its recorder a stand-in that presents itself
  as the shell, only on phones where that refusal happens. Diagnosis by @jlp9989-sudo. (#53)
  <!-- 🧪 VERIFYING — unit tests for the crash shape and the retry; the stand-in proven on the emulator
       2026-10-25 (forced in a test-only build, uid 2000: policy armed, sink + mic RECORDING, sink heard the
       tone at -17.5 dB). Not run in the Shizuku host. Needs the reporter's Honor and one WhatsApp call. -->
- **CallVault and Shizuku's watchdog no longer fight.** With off-Wi-Fi recording on and Shizuku's Watchdog
  or TCP mode on, each app kept restarting the phone's debugging connection, which stopped the other, and
  recording could stay down until Shizuku was removed. CallVault now uses the connection Shizuku set up
  instead of restarting it, leaves it open when you turn off-Wi-Fi recording off, and no longer takes
  Shizuku switching Wireless debugging off for your choice. Reported by a user.
  <!-- 🧪 VERIFYING: unit tests only. Reporter: a tester, POCO X7 Pro HyperOS 3, reports (15)/(16) 2026-10-22.
       Shizuku's side (TCP mode port, who wrote WD off) is inferred, not in our logs. Needs: Shizuku fork with
       Watchdog + TCP mode, CallVault standalone + Offline on, reboot; expect "armed by another app, used as
       it is" and no AdbdChurn line. -->
- **The Telegram pill no longer pushes the settings icon off screen.** Once the Telegram card was tucked away,
  its pill showed on every page and, beside a long page title, left no room for the settings icon. It now
  shows on the main screen only, and a title that does not fit is shortened instead.
  <!-- 🧪 seen on the OP9 by Claude 2026-10-21 (Recordings page: icon visible; main screen: both pills + icon). -->
- **Messages no longer send you to "Settings ▸ Experimental".** Notifications and errors about USB and
  Wireless debugging now say "in CallVault's settings", and app-call recording, resilient recording and the
  background helper are no longer described as experimental.
  <!-- 🧪 strings only, 15 locales; not seen in a live notification. -->
- **A recording whose phone copy could not be deleted stays in the list.** With Drive-only storage, if
  the phone refused to delete its copy after the upload, CallVault forgot the copy that was still there.
  Thanks to Vas Vakhulenko (@kabasik007).
  <!-- 🧪 VERIFYING — unit test only. -->
- **Other apps can no longer take over the recorder.** The channel our recorder uses to reach the app
  accepted a recorder from any app, which could then receive new recordings. Now only CallVault's own
  recorder is accepted. Thanks to Vas Vakhulenko (@kabasik007), whose fork found it.
  <!-- 🧪 VERIFYING — unit test; the OP9 daemon still connects after install (2026-10-20). -->
- **A recording whose number arrived late kept the wrong time.** When the number only reached
  CallVault after the call, the file was renamed with the time the call ended instead of when it began.
  <!-- 🧪 VERIFYING — unit-reasoned; needs a call where the number arrives late. -->
- **Contact names stay out of debug reports.** With a contact-first file-name format, the contact's name
  was left in shared debug logs; it is now replaced by a code like `[C:1a2b]`.
  <!-- 🧪 VERIFYING — unit tests; the OP9 log of 2026-10-20 shows `[C:8e83]@[PHONE_REDACTED]_…` for the
       Honor format. Needs a debug report shared with "Contact · Number · Date". -->
- **Settings updates the moment you switch modes.** After switching between built-in and Shizuku mode,
  some options kept the old mode's greyed-out state until Settings was reopened — so recording away from
  Wi-Fi could look available in Shizuku mode, and "Keep Wireless debugging on" stayed greyed in built-in
  mode.
  <!-- ✅ VERIFIED 2026-10-19 on the OP9 (Claude-run, tools/device-checks/mode-switch-check.sh): 24/24 checks
       across built-in → Shizuku → built-in on the same screen. Before the fix the same check failed. -->
- **Recordings named with a contact- or number-first format show their arrow, merge, and are found by
  search again.** Five of the eight file-name formats (four added in 2.4.5) have no in/out marker, and the
  list read nothing at all from them — no date, number, contact or direction. It now reads the date
  wherever it sits, picks out the number and the contact, and takes the direction from the call log.
  <!-- 🧪 VERIFYING — unit tests for all 8 presets; needs a real call recorded with "Contact · Number ·
       Date" on a phone, checking the arrow, a merge offer, and a name search. -->
- **Shizuku mode: the recorder comes back after Android kills it.** CallVault kept treating a dead
  Shizuku recorder as connected, so it never asked for a new one — calls could not be recorded (and app
  calls were never armed) until something else reset it.
  <!-- ✅ VERIFIED 2026-10-19 on the OP9 (maintainer-delegated): recorder killed → "binding is stale" →
       back in ~0.3 s with VoIP re-armed. Before the fix it stayed down ("Already bound" + 10 s timeout). -->
- **Greek and Persian summaries are written in the right language.** The summary prompt had no name for
  Greek (it asked for "EL"), and a Persian transcript was read as Arabic, so its summary came out in
  Arabic. (#46, #55)
- **Greek is treated as Greek letters,** not Latin: a Greek contact name can now help transcription, and a
  Greek call that comes back in Latin letters is decoded again, as Hebrew, Arabic, Russian and Chinese
  already were.
  <!-- 🧪 VERIFYING — unit tests only. -->

## [2.4.6] — 2026-10-14

Everything merged into `main` since 2.4.5. Built for the maintainer's own devices first; released only
after a few days with no regression. Status markers: 🧪 = built + tested (unit/on-device by us), awaiting
the maintainer's real-use confirmation; ✅ = maintainer-confirmed.

### Added

- **Master On/Off switch.** One tap turns all recording on or off — carrier **and** VoIP — from the home
  status card or a Quick Settings tile. Off stops the daemon and the keep-alive, silences the app-call
  prompt and the "call not recorded" warning, and **survives a reboot**. (A warm "Paused" state was built
  and then dropped — Pause and Off were indistinguishable in use.)
  <!-- ✅ On/Off VERIFIED 2026-10-11 (maintainer, OP9 standalone + Shizuku). Commits 83a3323e…1c800e60. -->
- **Greek transcription.** Greek (`el`) can be pinned as a transcription language. (#46)
  <!-- ✅ VERIFIED 2026-10-12 (maintainer). -->
- **Select all / clear all** in selection mode, on every library page — Recordings, Transcripts and
  Summaries. Shown as a row at the top of the list; tap again to clear, which keeps you in selection mode.
  <!-- (#1 was a backlog number, not a GitHub issue) ✅ VERIFIED 2026-10-12 (maintainer, "feels fine"). -->
- **Sort the call list** by newest, oldest, longest, or name, from a Sort chip. (#27)
  <!-- ✅ VERIFIED 2026-10-12 on device (OP9, maintainer-delegated). -->
- **Call identity in the transcript header** — the number, date and time now show at the top of a
  transcript, in the sheet and full-screen. (#27)
  <!-- ✅ VERIFIED 2026-10-12 on device (OP9, maintainer-delegated). -->
- **Allow screenshots with the app lock on** — a new setting lifts the screenshot block that app-lock's
  FLAG_SECURE imposed. <!-- ✅ VERIFIED 2026-10-12 (maintainer). -->
- **Speaker turns in the details file.** When "Write a details file" is on, the `.json` beside each
  recording now carries a `callvault` block with the speaker turns CallVault measured during the call and
  which channel is yours — so a tool processing the mono Drive copy can tell who spoke when without
  re-deriving it. Additive and namespaced, so BCR readers are unaffected. Carrier and app calls both. (#50)
  <!-- ✅ VERIFIED 2026-10-14 on device (OP12 standalone, maintainer-delegated), both paths:
       a real outgoing CARRIER call's .json carried the block — version 1, a trusted near_channel
       "A" consistent with the turns (first speaker B = far party), real A/B/silence speaker_turns;
       and a real WhatsApp VOIP call's .json carried version 1, near_channel "A" (near on the left
       by construction) and real speaker_turns with A/B/both(+)/silence. Shizuku path carries no
       speaker_turns by design (scrcpy captures+encodes in its own process). -->
  <!-- Thanks @eduardozacour for the report and the design. -->


### Changed

- **Contact names resolve at display time**, even when the file name has no number in it. A call saved as a
  number (contact-only file-name template, no contact at record time) now shows the contact's name once the
  contact is saved — and updates existing recordings — without re-recording. The file on disk keeps its
  name. Reported by a tester (b).
  <!-- 🧪 built + unit-tested + device-verified on OP9 2026-10-13; awaiting real-use confirmation. -->
- **Transcript/details sidecars reach Drive in "Immediately" sync too.** Daily/Weekly already copied them
  via the folder sweep; Immediately uploaded the audio only, orphaning the `.json`/`.md`. Now the sidecars
  are routed on Immediately as well, and deleting a recording also removes the `.json`. (#49)
  <!-- 🧪 merged 2026-10-12; shipping on the maintainer's accepted risk; not real-user-confirmed. -->
- **Transcribe again** is gone from a finished transcript's reading view; a **failed** transcription still
  offers retry. (#27, @mirror176) <!-- ✅ VERIFIED 2026-10-12 (maintainer "#4 is fine"). -->

### Fixed

- **Long calls draw a waveform and can be scrubbed, however long.** The waveform decoded the whole file
  into memory, so a long call threw an out-of-memory error and fell back to a flat line — and, since the
  waveform is the scrubber, left the timeline dead. It is now decoded in bounded time-windows, and the
  whole bar is a scrub target even before (or without) a waveform. (#52)
  <!-- 🧪 built + unit-tested + device-verified on OP9 2026-10-13; awaiting the S24U reporter's confirmation. -->
- **"Delete both copies" removes every copy.** Bulk delete of a Device+Drive recording deleted by stored
  URI and could strand a copy; it now deletes by name across folders, like a single-row delete, and clears
  the sidecar. <!-- 🧪 device-verified on OP9 2026-10-12; awaiting real-use confirmation. -->
- **Merge sees Drive-only calls.** A call that lives only on Drive can now be merged (download-then-merge),
  and numbers are matched across formats. <!-- 🧪 merged 2026-10-12; awaiting a real affected user. -->
- **No stray "Press to start recording" during an app call.** On One UI a VoIP call raised the telephony
  state too, so the carrier service posted its "Call in progress — Press to start recording" notification
  (with a Record button) and left it in the shade for the whole call, beside the recording that was already
  under way. The carrier path now stands aside silently and stops. (#54)
  <!-- 🧪 built + unit-tested 2026-10-13; needs a real two-sided VoIP call to confirm on device. -->

## [2.4.5] — 2026-09-30

2.4.4 was published briefly and pulled the same day after the cut-off bug below was found; 2.4.5 is 2.4.4
plus that fix, a new language, and a vivo tip.

### Added

- **Persian (Farsi) and Arabic app languages.** The app interface can now be set to Persian (فارسی) or
  Arabic (العربية) — Settings → Language. Right-to-left layout throughout.
  <!-- 🧪 VERIFYING 2026-09-30: full values-fa + values-ar, build + tests green, both in the locale config.
  Persian is machine-translated (awaiting a native review). Arabic is a community contribution covering
  ~98%; the ~22 newest strings, the What's-new arrays and the plurals were machine-filled and are flagged
  for the contributor to review. -->
- **Save transcripts and notes beside your recordings.** A new Settings option (off by default) writes the
  transcript, notes and summary as a `.md` text file with the same name as the recording, in the same
  folder — so copying the folder to a PC carries the text with the audio. Turning it on also backs up the
  ones you already have.
  <!-- 🧪 VERIFYING 2026-10-01: TranscriptSidecar reuses MetadataSidecar + the transcript renderer; written
  when a transcript completes or a note is saved, removed when the recording is deleted; build + tests
  green; not yet confirmed on a device. -->
- **More filename templates.** Added contact- and number-first orders (Contact · Number · Date, Number ·
  Contact · Date, Contact · Date, Number · Date), so a PC folder can be grouped by who the call was with.
- **Export and import your settings.** A row at the bottom of Settings saves your preferences to a file and
  restores them from one — handy for a new phone. Device-specific things (pairing, folders, this phone's
  setup) are deliberately left out.
  <!-- 🧪 VERIFYING 2026-10-01: AppPreferences.export/importToJson with a vetted allow-list; build + tests
  green (round-trip + device-key exclusion); not yet confirmed on a device. -->

### Changed

- **vivo/iQOO: a useful tip when only your side of an app call records.** On vivo phones the other
  person's voice in app calls is silent until you turn on vivo's own "In-app call recording" (Recorder
  app → In-app call recording + Auto-start recording). When that happens, CallVault now points you to
  that setting instead of blaming the other app. See SUPPORT.md.
  <!-- 🧪 VERIFYING 2026-09-30: reported working by a vivo user; not yet confirmed on a vivo by the
  maintainer. dev-note 2026-09-30-vivo-in-app-call-recording-toggle.md. -->

### Fixed

- **No false "a call was cut off" message.** In 2.4.4 the new cut-off rescue could show "a call was cut
  off" for a call that had actually recorded fine — it mistook a leftover temporary file from an older
  version (which carried no recovery note) for an interrupted call. The rescue now only acts on a file it
  can attribute to a real interruption; an unlabelled leftover is left alone, never published and never
  reported.
  <!-- 🧪 VERIFYING 2026-09-29: unit-tested (a no-note staged file is left alone, never saved/notified);
  the OP12's triggering leftover was already consumed by the 2.4.4 build, so the fix was not re-triggered
  on-device. -->

## [2.4.4] — 2026-09-29

### Added

- **A cut-off call is saved.** If your phone closes CallVault in the middle of a call (some phones do this
  to save battery), the part that was recorded before it closed is now kept, published to your recordings,
  and a notification tells you the call was cut short — instead of the call simply vanishing.
  <!-- 🧪 VERIFYING 2026-09-29: verified on the OP9 (force-stop mid-call, Opus recording plays up to the cut,
  card + notification shown). AAC/m4a cut-off files not yet tested; a very old build's leftover has no
  recovery note and saves under a generic name. -->
- **Pair again without reinstalling.** If Android forgets CallVault's Wireless-debugging pairing (it deletes
  one that has gone unused for about a week), CallVault now notices, tells you, and offers **Pair again** on
  the Home card and in Settings ▸ Reliability — so you no longer have to reinstall to recover. Turning on
  Offline recording keeps the pairing from expiring.
  <!-- 🧪 VERIFYING 2026-09-29: verified on the OP9 (forget pairing → card + notification → pair again →
  recorder back, card clears itself). -->
- **You are told sooner when an update is out.** A popup when you open the app (once per version) and a
  notification, alongside the existing dashboard banner; the background check now runs every 6 hours and the
  check-on-open is no longer gated for hours. Truly instant push is not possible (there is no server; the
  app polls GitHub).
  <!-- 🧪 VERIFYING 2026-09-29: logic unit-tested; the on-screen popup needs a release newer than the
  installed build to appear, so it is first seen by users updating past 2.4.4. -->

### Changed

- **Settings your phone's Android version cannot use are greyed out**, with the reason ("Needs Android 14 or
  newer"), instead of appearing to work and silently doing nothing. Recording app (VoIP) calls needs
  Android 14; Resilient recording needs Android 13. If one was already on, it is switched off once and a
  notification says which and why. Phones on Android 14 and newer are unaffected.
  <!-- 🧪 VERIFYING 2026-09-29: version rules unit-tested both sides; not yet seen on an Android 12/13 device. -->

### Fixed

- **vivo/iQOO app calls: the crash that stopped recording is fixed, and a freeze after a one-sided call is
  gone.** On vivo phones your own voice in app calls, and normal phone calls, now record. **To record the
  other person's voice in app calls, turn on vivo's own "In-app call recording" in the built-in Recorder
  app** (Recorder → In-app call recording + Auto-start recording); vivo blocks apps from capturing the
  internal call audio until that is on. See SUPPORT.md for the steps.
  <!-- 🧪 VERIFYING 2026-09-30: crash/own-voice confirmed by the reporter; far-side capture reported working
  by a vivo user after enabling OriginOS Recorder's In-app call recording toggle (dev-note
  2026-09-30-vivo-in-app-call-recording-toggle.md). Earlier "impossible without root" verdict held only with
  that toggle OFF (the default). Not yet maintainer-confirmed on a vivo device. -->

- No misleading "an update removed a permission — turn Wireless debugging on" message on phones whose
  maker blocks that permission and where recording is working anyway; it now points to the correct
  device setting instead.
  <!-- 🧪 VERIFYING 2026-09-29: verified on the OP9 (no card while the recorder relaunches over Offline
  recording without the grant). -->

## [2.4.3] — 2026-09-28

There was no 2.4.2 release: 2.4.2 existed only as the test builds `v2.4.2-rc1` and `v2.4.2-rc2`. The next
release is numbered 2.4.3 so that people on those test builds are offered it — the updater of their
build cannot see a final 2.4.2 as newer (fixed below, for every test build from now on).

### Added

- **Record only the contacts you choose.** For incoming and outgoing phone calls separately, a fourth
  choice beside record all / ignore all / ignore selected: **Record only selected contacts**. Only the
  numbers you pick are recorded automatically; every other call shows the Record button instead, so you
  can still record one by hand. A call with a hidden number cannot match the list, so it is not recorded
  automatically — the option says so. It keeps its own list, separate from the ignore list. The section
  heading is now "Which contacts to record". User request.
  <!-- 🧪 VERIFYING as of 2026-09-27: emulator, simulated incoming calls — listed number recorded, unlisted
       offered, 2 runs each; settings screen and picker checked. Outgoing path shares the rule, not run.
       Not yet on a real phone. -->

### Fixed

- **Model downloads no longer end in "The download was damaged".** A download of a transcription or summary
  model that had gone wrong on the phone — interrupted and resumed badly, or written by two attempts at
  once — failed its check and was offered back as "190 MB of 190 MB, Resume", which failed again every
  time. The app now looks at what an earlier attempt left before downloading: a damaged file is deleted and
  fetched again, a finished one is checked and installed, a partial one is resumed only from exactly where
  it stopped, and only one attempt writes the file at a time. A failed check downloads once more from the
  start before saying anything. The debug log now records each download attempt — resumed or fresh, how far
  it got, how fast, and why it ended — so a report like this can be read instead of guessed. User report.
  <!-- 🧪 VERIFYING as of 2026-09-28: emulator, real downloads of the small model — a planted full-length
       damaged leftover was deleted and re-fetched, a genuine 60 MB partial resumed and verified. The
       stop-and-restart race itself was not reproduced. Not yet on a real phone or the reporter's. -->

- **With Resilient recording on, every call records.** On some phones (reported on a Redmi Note 10 Pro,
  Android 13) every second phone call was lost: the recorder handed the new call an audio buffer left over
  from the previous one, and the capture died in its first moment with nothing recorded. It now lets go of
  each call's buffer when the call is handed over, and never picks up a dead one. Private report.
  <!-- 🧪 VERIFYING as of 2026-09-28: built from the log and code reading; NOT reproduced — the emulator
       cannot run the handoff at all (Android 16), and our phones showed no leftover buffers. To settle:
       Resilient recording on (OP9, Android 14), three phone calls in a row, all three recorded; then the
       reporter's phone. The fallback to normal capture when a handoff dies at call start is NOT built. -->

- **App calls record on vivo and iQOO phones.** On vivo's Android (OriginOS / Funtouch) every WhatsApp,
  Telegram or other app call failed to record: vivo changed a part of Android that CallVault's recorder uses,
  and it crashed there. CallVault now builds that part of the recording the way scrcpy does for the same
  crash, only on phones where the normal way fails, so no other phone changes. Private report (iQOO,
  Android 16).
  <!-- 🧪 VERIFYING as of 2026-09-28: the new route was forced on the OP9 (Android 14) in a throwaway build —
       WhatsApp call, sink built without the vendor constructor (state=1), far side read in full (peak 23915,
       no stand-ins), sync ±10 ms, audio for all 29 s. Never run on a vivo phone. To settle: the reporter's
       app call on his iQOO. -->

- **App-call recordings stay in sync (#41).** In WhatsApp and other app calls the two sides — your
  microphone and the other person's voice — are captured separately and combined, and until now they
  were combined in the order they arrived. On phones that keep taking the microphone away and giving it
  back during a call, your side kept stalling and the other person drifted later and later — more than
  six seconds by the end of a two-minute call on a Galaxy S21 Ultra. The two sides are now combined by
  the moment each was captured, so a stall on one side leaves a gap on that side and never moves the
  other. Present since app-call recording was introduced.
  <!-- ✅ VERIFIED 2026-09-26: the #41 reporter confirmed the sync is fixed on v2.4.2-rc1 (Galaxy S21 Ultra),
       relayed by the maintainer. Also measured flat on the OP9 (−8…+10 ms over 40 s). -->

- **Typing a note works again.** The note field on a recording's page was being redrawn from the
  database after every keystroke, so fast typing lost letters or swapped them, and nothing said the
  note had been kept — it read as "you cannot save a note". The field now keeps what you type, saves
  a moment after you stop, and says **Saved** beside its title. Present since 2.2.0; reported on 2.4.1.

- **People on a test build are offered the final release.** The in-app updater ignored everything after
  the "-" in a version, so a phone on `2.4.2-rc2` counted as already having 2.4.2 and was never offered it.
  A test build now counts as older than the final release of the same number.
  <!-- 🧪 VERIFYING as of 2026-09-27: unit-tested only (UpdateVersionTest). Proof in the field comes with the
       first test build that carries this fix and is then updated to its final. -->

- **No "Call in progress" notification left behind after a call.** Sometimes, after a call ended, the
  call's notification stayed in the shade — "Recording in progress" or "Call in progress — Press to start
  recording". Swiping it brought it straight back, and tapping Record raised "An unexpected error
  occurred"; only force-stopping the app cleared it. The notification is no longer re-posted as the
  recording stops, a leftover one is replaced by "Ready to record calls" within a couple of seconds, and
  tapping a leftover's buttons now simply clears it. Seen on 2.4.1 on a OnePlus 12, a Samsung and a LAVA.
  <!-- 🧪 VERIFYING as of 2026-09-27: race forced on the emulator (leftover healed; Pause on a leftover
       ends the stray service); normal and offered calls clean. Not yet on a real phone. -->

## [2.4.1] — 2026-09-22

### Added

- **A search line at the top of Recordings, Transcripts and Summaries.** On Recordings, type a name and
  the list narrows to that contact, with the names of contacts you have recordings with offered as you
  type; it replaces the Contact filter chip. On Transcripts and Summaries, type a word and only the calls
  in which it was said remain, each showing the words around the match. Words match from their start, so
  the list narrows as you type. The magnifier in the header, and the search sheet it opened, are gone —
  the search is on the page itself.

- **An option to start recording an outgoing call only when the other person answers.** Off by default,
  under Settings → Recording → Outgoing calls. With it on, an automatically recorded phone call you
  place begins at the pickup instead of at the dial, so the file holds the conversation and not the
  ringing, and a call nobody answers leaves no file. App calls too, when the app shows a call timer on
  its notification — WhatsApp does; an app that shows none is recorded from the start as before. If the
  phone cannot say whether the call was answered, it is recorded from the dial as before — the option
  never costs a call.

- **Shizuku recordings get speaker labels (#38).** A Shizuku recording is already stereo — you on one
  side, the other person on the other — but CallVault had no way to read that, so transcripts came out
  as unattributed text. It now works out who spoke from the file itself while transcribing it, so the
  labels appear on the transcript exactly as they do in built-in mode. Recordings made before this
  update get them too: open one and choose **Transcribe again**.

### Fixed

- **App-call recordings on Android 14 and earlier now carry the contact's name.** The name comes from the
  calling app's own call notification, and on Android 14 the way the system describes that notification
  differs from Android 15 and later — CallVault only understood the newer form, so every WhatsApp, Telegram
  or Signal recording on an Android 14 phone was named by time alone. Both forms are read now, and if the
  notification is not there yet at the instant the call starts, CallVault looks again a few seconds in.

- **An update in Shizuku mode no longer costs you the next call.** Installing an update left the old
  recorder running with a path to an app file that no longer existed. It kept answering, so nothing
  looked wrong — and the next call recorded nothing, with no error, until the app was next opened. The
  old recorder is now properly retired as part of the update, and a fresh one is ready before any call
  arrives. As a backstop, every recorder CallVault talks to is asked which app file it was started from,
  and one started from an app that has since been replaced is retired on the spot. If a call is being
  recorded at the moment an update lands, that recording is left alone. Present in every earlier version
  with Shizuku mode, including 2.4.0.

- **App-call recordings now report how their two sides lined up (#41).** A user hears the other person
  a beat early in WhatsApp recordings. The two sides of an app call are captured separately and
  combined, and until now nothing measured how well; with debug logs on, every app call now logs the
  offset between the two sides as it goes, everything that can shift one side (a silenced or re-taken
  microphone, a dropped or late chunk), and where the sound was playing — earpiece, speaker or
  Bluetooth. Diagnostics only; the recording itself is unchanged. If you hear this, turn on debug logs,
  make one call, and share the log from Settings → Debug.

- **A transcript line shared by both speakers is cut where the speaker changes.** Whisper decides where a
  line ends by the sentence, not by who is talking, so when one person answered the other inside a single
  line the transcript could show neither name for it, or one long unbroken paragraph. A line is now split
  at a pause where the other person takes over, and the pieces of one person's turn are shown as one row
  each — one row per turn — instead of one row per sentence.

- **A transcript that came out in the wrong alphabet is decoded again.** With the language pinned to
  Hebrew (or Arabic, Russian, Chinese) a short call could still come back in English on some phones —
  the language setting is a strong hint to the recogniser, not a guarantee. When the text comes back in
  Latin letters under a non-Latin pin, the recording is transcribed again with different decoding
  settings and the first clean result is kept. Recordings longer than three minutes are not retried.

- **A transcript line could go unlabelled even though only one person spoke in it.** On some phones a
  voice is faintly picked up on the other side's channel as well, and those moments were being read as
  both people talking at once — enough of them and the line was left without a name. A speaker is now
  named when they are the only one who spoke alone in that line.

## [2.4.0] — 2026-09-19

### Added

- **A home screen, with Recordings, Transcripts and Summaries as their own places.** Transcripts and
  summaries used to be things that happened to a recording; now each has a page you can open, and the
  app reopens wherever you were last.

- **Audio can be brought in from outside.** Pick a file from the Transcripts page, or share one to
  CallVault from any other app — a WhatsApp voice note, for instance, which no file picker can see.
  CallVault asks what you want it for:

  - **Import and transcribe** keeps the audio and adds it alongside your calls.
  - **Transcribe only** gives you the words and deletes the audio once the transcript is safely saved.

- **A transcript has a page of its own to be read on**, with a note you can write against it, and a
  badge on the row when the words are all that is left.

- **Row menus and multi-select.** Every transcript and summary has a ⋮ menu — delete, share, save — and
  a long press picks several at once.

- **A notification when a transcription finishes**, and one when it does not.

- **A way to join the Telegram group from the home screen**, for anyone who would rather ask than open
  an issue.

### Fixed

- **Restarting the phone could leave it not recording, silently and for good.** Recovery decided it
  could not act, and the one thing that would have let it act was the thing it was refusing to do.
  Reported by nobody — it was found on the maintainer's own phone, and it had been there for releases.

- **Setup could not be completed on Android 17.** Android 17 stopped telling apps whether Developer
  options and USB debugging are on, so CallVault believed they were off and sent people to a settings
  screen they had already visited, with no way forward. It now works this out for itself instead of
  asking Android. Existing users on Android 17 were also told, wrongly, that their setup was broken
  and that calls had not been recorded when they had. Reported by @teou1 and @siongui in #40.

- **Shizuku is started again when CallVault has to stop it.** CallVault sometimes restarts Android's
  debugging service, which takes any running Shizuku server down with it — including one other apps
  were using. It now puts it back, and says so. Reported by @johnwick113 in #39.

- **The "CallVault cannot record right now" warning now goes away by itself** once recording is
  working again, instead of staying until the next restart.

- **The USB debugging switch in Settings no longer flips itself back off** after you turn it on.

## [2.3.0] — 2026-09-11

### Added

- **Calls that were really one conversation can be merged into one recording.** A call drops and you
  ring each other back; to you that was one conversation, but it arrives as two recordings. Open the
  ⋮ menu on the call that started it, choose *Merge with another call*, and tick the ones that
  continued it — they join in the order you tick them, numbered as you go, so you can see the order
  before committing to it. It works for any number of calls, and a merged call can be merged again.

  The join is lossless and takes a moment: nothing is re-encoded, so the merged recording contains
  the original audio exactly. The transcript, marks, tags, star and note come across with it, timed
  to the merged recording, and a mark is dropped at each seam so the joins are somewhere you can
  jump to.

- **And they can be un-merged again**, from the same menu, getting every original call back with the
  transcript and marks it had. This works because the merged recording physically contains the
  originals, so taking it apart is an exact cut rather than a reconstruction — which is what makes it
  safe for a merge to leave you with one recording instead of two copies of everything.

  By default the calls a merge was made from are removed, and the dialog says so before you confirm.
  *Settings ▸ Storage ▸ Keep the original calls* keeps them on the phone as well; un-merging works
  the same either way.

- **A bug report can be saved as a file.** *Share* now has *Save* next to it, which opens Android's own
  save dialog so you choose the folder and the name. Both halves of the report go into one text file.
  The report used to exist only in CallVault's private storage, where no file manager — and no
  `adb pull` — can reach it, so the only way to get it off the phone was to send it through another
  app. Asked for by @mirror176 in #28 and #29.

### Changed

- **The first-run notice no longer holds you back with a timer.** Continue used to stay disabled for
  five seconds whether or not you had read anything. A forced wait does not make anyone read; it
  makes them wait, and it charged the time again on every reinstall and every phone someone set up.
  The notice still has to be scrolled to the end and acknowledged — both of which are the reader's
  own doing. Reported by @mirror176 in #27.

- **What's New says one line per change instead of several paragraphs.** The newest release is
  written out as a scannable list, releases you skipped keep their headline so you can see you
  missed them, and a link goes to the full release notes on GitHub, where being thorough costs
  nobody anything. Reported by @mirror176 in #27, who had to "parse through" the 2.3.0 note.

- **A journal of the first setup is now always kept, and can be shared.** The debug log is off until
  you switch it on, so the first minutes after an install — when setup either works or does not —
  were recorded nowhere, and by the time anyone asks for a log the moment has passed. This one is
  small, narrow and always there: only the steps that get recording working (finding the ADB service,
  connecting to it, starting the recorder, the grants and the modes), never anything about a call,
  its audio or its text. It is capped, it stops once a recorder has connected, and *Settings ▸ Debug*
  can read, share and delete it whether or not logging was ever switched on.

### Fixed

- **A transcription you started no longer posts a "your phone may get warm" notification.** You had
  just confirmed a dialog saying the same thing. Automatic transcriptions — nightly, or after a call —
  still show it, since nothing else tells you they are running. A run you started that is expected to
  take eight minutes or more keeps it too: without it Android may stop the job at ten minutes, and a
  stopped transcription starts again from nothing. Reported by @mirror176 in #31.

- **Automatically recorded calls no longer flash "Press to start recording".** The recording
  notification was posted before the service had acted on the call, so for a moment it offered a
  Record button for a call that was already being recorded — and did the same again as the recording
  ended. Recording was never affected. Reported by @mirror176 in #31.

- **A recorded call shows one notification instead of two.** While a phone call was being recorded, "Ready
  to record calls" stayed in the shade next to the recording notification — saying the app was ready to record
  while it was already recording. The recording notification now takes its place for the length of the call,
  and "Ready to record calls" comes back when it ends. Reported by the maintainer while checking #31.

- **Transcription progress no longer stalls at about three quarters and then jumps to the end.** The
  figure between whisper's own reports was drawn on a curve that read 75% at the moment the job was
  expected to finish, so a quarter of the bar was never used. It now follows the clock to about 90% by
  the expected finish, and keeps creeping if the job runs long. Summaries get the same fix. Reported by
  @mirror176 in #33.

- **Rotating the phone no longer looks like it restarts a transcription.** The percentage is
  predicted between whisper's own reports, and the clock behind that prediction lived on the screen
  showing it — so turning the phone threw it away and the figure fell back to 1% and climbed again.
  The transcription itself was never affected and always finished on time, but there was no way to
  tell that from the outside. The figure now belongs to the run producing it, and a rotation cannot
  touch it. Reported by @mirror176 in #34.

- **Deleting a call now stops its transcription.** The run used to carry on to the end, producing a
  transcript of a recording that no longer existed — and because one transcription runs at a time,
  everything queued behind it waited for a result that was thrown away. Deleting the recording now
  ends its run, and the queue moves straight on. Reported by @mirror176 in #35.

- **The microphone indicator no longer stays on after a call.** When Android tears a capture down
  mid-call, CallVault rebuilds it and the recording continues whole — but Android can leave the torn-down
  capture's microphone marker running, so the green dot stayed lit with nothing recording. Stopping the old
  capture turned out not to clear it; replacing the background recorder does. A few seconds after a call ends,
  CallVault now checks for exactly that and, if nothing is recording and the recorder can be brought straight
  back, replaces it. It never does this during a call, and if the recorder could not come back it leaves the dot
  rather than risk the next call.


- **CallVault no longer switches off a debugging switch you turned on yourself.** Wireless debugging
  that CallVault enabled is still switched off when it is done with it — but a switch you flipped is
  yours, and it is left alone. It used to be taken away within a second, with a note suggesting you
  disable USB debugging instead, which costs you the thing you wanted. Reported by @mirror176 in #30,
  who uses it to reach his phone from a PC.

- **Turning on off-Wi-Fi recording says what actually failed.** Every failure produced the same
  sentence — "connect to Wi-Fi once, then try from Settings" — including on a phone already on Wi-Fi
  with Wireless debugging on. It now distinguishes Wireless debugging being off, the phone's debugging
  service being unreachable, and the local port not coming back. Reported by @mirror176 in #30.


- **A bug report can be shared without switching logging on first.** Share was only offered once a log
  file existed, so reporting anything meant enabling logging, reproducing, disabling it again — and the
  most useful half of a report needs none of that. The report always carries the configuration header
  (mode, transport, which switches are on, whether the recorder is connected) and the setup journal
  when there is one, so it is now offered whenever logging is off.

- **The log viewer can actually be read.** It was a small popup that cut every line off at the right
  edge, gave no sign it could scroll, opened at the oldest lines and closed when the phone was turned.
  It now fills the screen, wraps long lines — a switch turns that off for one line per row with
  sideways scrolling — shows scrollbars, opens at the newest lines and stays open when you rotate.


- **The transcript no longer changes size as you read it.** It opened at about half the screen with
  the playback controls out of sight, grew as you scrolled, collapsed again when the phone was turned
  and opened full the next time — because its height followed however much of the text had been drawn
  so far. It is now a stable near-full sheet with the controls where you left them. Reported by
  @mirror176 in #27.

- **Cancelling a transcript deletion puts the transcript back.** The sheet closes before the
  confirmation so the dialog is not sitting on top of the text it is asking about, but saying no then
  left you back at the list. Reported by @mirror176 in #27.


- **Updating the app no longer leaves it unable to record the next call.** Installing an update stops
  CallVault's background services and the privileged recorder that captures the audio, and until now
  they were only brought back if the update had also cost the app a permission. If it had not — the
  usual case — nothing restarted them, and a call arriving in that window woke the app, started a
  recording and produced no file. Found the hard way: a thirteen-minute call, eight minutes after an
  update, with the call right after it recording perfectly.

- **A line spoken after a long pause is no longer timestamped as if it came before it.** Tapping a
  line in a transcript jumps to that moment in the call — except after a silence, where it could land
  more than ten seconds early, on the wrong speaker. Reported by a user who noticed it on a call that
  was transferred, with a long hold in between.

  The cause is in the speech detection: it removes the silence before transcribing, and every pause,
  however long, was being treated as a tenth of a second when the times were mapped back. Times are now
  put back against the speech that was actually there. Checked against the recording the reporter
  attached: the line that was stamped at 1:16 is now at 1:28, where it is really said.

- **Playing a voicemail no longer counts as a call that failed to record.** CallVault spots app calls
  by the phone switching its audio into "communication" mode, because Android offers nothing better —
  but a voicemail app takes that same mode to play through the earpiece. Every voicemail played, and
  every resume after a pause, was announced as an app call that had gone unrecorded, and was written
  into the app's health record as a missed call. Reported by a user who found the warnings only stopped
  when he switched to Shizuku, which turns app-call recording off entirely.

  CallVault now checks whether anything on the phone is actually capturing audio for a call before it
  says a call was missed. It never withholds a recording on that basis — only the warning — so a call
  can still be recorded even where the check cannot confirm it.

- **An app you have switched off for recording can no longer produce a "call not recorded" warning.**
  The per-app choice was consulted after two of the checks that raise it, so an excluded app still
  warned you whenever the recorder was not ready or the folder was unwritable.

- **The crackling in call recordings is fixed, and both causes of it are.** On phones that could not
  quite keep up, the recorder threw away a 21-millisecond fragment of the call and joined the audio
  either side of it — silence sounded fine, but a cut through the middle of a word became a click.
  Reported by someone who noticed it only when there was speech. Fragments are no longer dropped, and
  the part of the recorder that reads the microphone now runs on its own, so nothing else being slow
  can starve it. If a phone still loses audio, the recording says how much rather than hiding it.

- **Switching the recording format to AAC no longer costs you the next call.** Choosing a format in
  the setup wizard kept the previous format's bit rate, which some phones' encoders refuse outright —
  and a refusal meant a call that recorded nothing at all, silently. The format now brings a workable
  bit rate with it wherever you choose it, and if a phone still refuses, the recorder tries again at
  the rate that format is meant for instead of giving up.

- **A recording that never starts now says so.** The recorder could accept a call, fail to open the
  microphone, and leave you with nothing — no error, no file, nothing in the log. It now checks that
  capture really began and tells you when it did not.

- **CallVault no longer recommends a USB setting that stops Shizuku.** Changing the phone's Default
  USB configuration restarts Android's debugging service, and Shizuku's server stops with it — so the
  advice that makes recording more reliable for everyone else broke the setup of anyone using Shizuku,
  as one of them reported. That advice, and the USB debugging switch beside it, are now explained
  rather than recommended in Shizuku mode. The setting is also never changed during a call, where
  applying it would have ended the recording in progress.

- **The list keeps your place.** Scrolling a long way down, opening a recording and coming back put
  you at the top of the list again. A **Top** button also appears once you have scrolled far enough
  to want it.

- **A recording's Drive badge appears when the copy lands**, instead of on the next launch. Copying
  to Drive happens in the background — after a call, or after a merge — and the list only read the
  catalogue once, so a recording could sit there looking device-only for as long as the app stayed
  open.

- **Transcription no longer says a two-minute call will take three hours.** The estimate is learned
  from finished runs, and a check meant to reject an impossible reading let it through on any phone
  that had not measured one yet — so a single bad reading became that phone's permanent opinion of
  itself and was quoted back for the next dozen runs.

  The way a run was modelled was wrong underneath that, too. It was treated as purely proportional to
  the length of the call, when a run also loads an 874 MB model before it looks at any audio, and
  whisper does a full 30 seconds of work on anything shorter than 30 seconds. A ten-second clip
  therefore measured as a phone six times slower than it is. Both parts are now measured separately,
  so a short clip and a long call agree about how fast the phone is.

  Until a phone has timed one run, the confirmation now says the first one may take a while rather
  than quoting a figure measured on somebody else's hardware. Estimates already stored are discarded
  once, because they were measuring a different thing; the next run replaces them.

  The quoted time is also rounded up rather than down. Truncating threw away up to 59 seconds on
  every estimate, on top of an estimate that already aims at the middle — so it was biased short
  twice over, and a run that overshoots what it promised reads as a hang.

- **Turning the phone no longer throws away what you were doing.** Rotating closed the recording you
  had open and dropped you back at the top of the list — reported by someone who rotates deliberately,
  to read a longer transcript and get a wider waveform. The same thing quietly cleared a multi-selection
  part-way through choosing, closed the transcript sheet and its search, and dismissed whichever dialog
  was open, including the bulk-delete one after you had picked which copies to remove. All of it now
  survives the turn, and a recording that was playing keeps playing on the screen it belongs to.

- **The app lock no longer asks again every time you rotate.** Turning the phone counted as leaving the
  app, so it demanded a fingerprint each time — while a phone that flips between angles in your hand
  could ask several times over. It now tells a rotation apart from actually leaving: backgrounding the
  app, or closing it from recents, still locks it exactly as before.

- **The unlock screen no longer flashes on every open.** A card reading "locked", with an Unlock button,
  was drawn for a moment before the fingerprint prompt appeared and again as it disappeared. That card
  exists only so a prompt dismissed by accident does not leave force-stopping the app as the only way
  back in, and it now appears only in that case.

## [2.2.1] — never released on its own; everything here ships in 2.3.0

A maintenance release built entirely from what people reported after 2.2.0 went out. Nothing here is
a new capability; all of it is something that was wrong, or something CallVault could not tell you.

### Fixed

- **Opening the app is fast again, and stays fast as your library grows.** 2.2.0 re-read the length of
  every recording the call log could not answer for, every single time the list was drawn — one file
  open and one media parse each, on the main path. With a few dozen calls the list took long enough
  that a recording made minutes earlier looked as though it had never happened, and the delay grew
  with the size of the library rather than staying constant. A recording's length is now read once
  and remembered, so a list that has been drawn before comes back immediately.

- **CallVault no longer says Drive backup has stopped when it plainly has not.** Two people were
  warned that their recordings were not reaching Google Drive while every one of them was arriving
  correctly. The sweep skipped over a recording whose Drive copy was already there without recording
  that it had seen it, and the health check then read that silence as age, and age as failure. A copy
  that is present is now stamped as present, and the warning needs evidence about the present rather
  than an absence of recent news.

- **Three places that were still in English regardless of your language.** The headings inside an
  exported transcript, the count of selected apps, and the back button's description now follow the
  app's language like everything else.

### Added

- **The debug report now says who is holding the microphone.** If the phone shows the green microphone
  dot when no call is happening, the report lists every audio capture the system currently has open,
  which application each belongs to, and whether it was ever closed — and separately counts CallVault's
  own privileged recorder processes, of which exactly one should ever be running. This exists to settle
  a problem that has so far only been reproducible on someone else's phone.

### Documentation

- **The setup wall on OPPO, OnePlus and Realme phones is written down.** On ColorOS and OxygenOS the
  developer option CallVault needs is called *Disable system optimization* rather than the name every
  other guide uses, and it is invisible unless the phone's language is set to English — so people
  reasonably concluded the option had been removed and that CallVault simply did not work on their
  phone. The README now names both wordings, says where the option hides, and notes that it applies to
  Shizuku mode too.

- **The in-app "What's new" note had no 2.2.0 entry**, so the largest release the app has had announced
  itself with the note from the release before it.

## [2.2.0]

A release about the parts of using a call recorder that are not the recording: finding a call again,
controlling one while it is happening, and being told when something has quietly stopped working.

### Added

- **Mark a moment while you are talking.** A button on the call notification drops a bookmark at the
  point you press it; the recording's page shows them as chips that play from there. It works on
  phone calls and app calls alike, and the marks are positions in the saved audio, so they stay
  correct even if you paused.

- **App calls have controls at all.** Until now a WhatsApp or Signal recording in progress could be
  started and finished with nothing to stop it. It now carries its own notification with pause,
  resume, stop and mark — the same ones a phone call has.

- **An app call interrupted by a phone call stays one recording.** Take a cell call in the middle of
  a WhatsApp call and come back, and it used to arrive as two separate files. The app recording is
  now held open across the phone call and continues into the same one. The microphone is genuinely
  released for the phone call — it has to be, or the phone call's own recording suffers — so the held
  stretch is absent rather than recorded.

- **Choose which apps get recorded.** Every app is on by default; switch one off and its calls are
  never recorded. Useful where consent law differs, or for an app you simply would rather leave alone.

- **Stars and tags.** Star the calls worth keeping and filter the list to them; label calls with your
  own words and filter by those. A tag can be renamed or removed everywhere at once, which is the
  only way to fix a typo already applied to forty calls.

- **Export a transcript** as plain text, Markdown, SRT, VTT or JSON. The subtitle formats mean a
  recording and its transcript can be opened together in any video player.

- **Search covers summaries and notes**, not only the spoken words. A call is now findable by what its
  summary concluded, or by something you wrote about it afterwards.

- **An optional app lock**, using your phone's own unlock, before any recording or transcript is shown.

- **Housekeeping that is not only about age.** Alongside deleting recordings past a chosen age, you can
  now cap how much space they may take, or discard very short ones — a misdial or a call that rang
  out. All off by default, and a starred recording is never deleted automatically, even if that means
  the cap is not met.

- **CallVault says when it has stopped working.** If recording cannot start after a reboot, or
  recordings stop reaching Google Drive, you are told. Both of those used to be silent, and the way
  you found out was a call that was not there.

- **An optional BCR-compatible details file** beside each recording, so tools built for BCR — such as
  bcr-gui — can read your calls' number, contact and direction. Off by default.

- **Long calls can be transcribed.** They are decoded and transcribed in passes rather than all at
  once, which is what used to exhaust memory on anything long.

### Changed

- **One Share button in a transcript**, offering plain text or a file, instead of separate Copy,
  Share and Export. Long-press a line to copy just that sentence; a single tap still plays from it.

- **The summary model is smaller** — 2.62 GB instead of 3.46 GB — by using the quantisation-aware
  build rather than a plain quantisation of the full model. Same model, fewer gigabytes to download
  and to hold in memory.

- **Offline recording states its limitation up front.** A reboot clears it, and it returns as soon as
  the phone joins any Wi-Fi network for a few seconds. It does not need internet, and any access point
  will do — wording that used to make a ten-second fix sound like a trip home.

### Fixed

- **Nothing appears in your storage folder until a recording is complete.** Syncthing, FolderSync and
  Nextcloud upload whatever they find, so a file that grew during the call was being backed up
  truncated. Recordings are now written privately and published whole.

- **An app call no longer loses its speaker separation.** The capture had both sides apart all along
  and was discarding it at the downmix, so app calls arrived with no speaker labels while phone calls
  had them.

- **A transcript with malformed text no longer takes the app down.**

- **Transcription and summarisation no longer stop when the screen goes off.**

- **Call details survive on Android 13.**

## [2.1.2]

Fixes a transcription regression introduced in 2.1.1.

### Fixed

- **The opening of a call could be lost.** 2.1.1 changed the transcriber to weigh several candidate
  readings rather than take the first. On a call that begins with music or a tone, that change
  combined badly with the new silence-skipping: the first minute and a half of a real call came back
  as nothing at all, and one word could repeat dozens of times in a single line. Weighing candidates
  has been switched back off. Silence-skipping stays — on its own it produced the most complete
  transcript of everything tested, repaired two places where the old version had got stuck repeating
  itself, and is faster than 2.1.1 was.

## [2.1.1]

Transcription and summaries got faster and less wrong, without a bigger model.

### Changed

- **Transcription is faster than it was, while doing more work.** Silence is now skipped before the
  model ever sees it, and the decoder considers several candidate transcriptions rather than taking
  the first word that comes to mind. Measured on a real four-minute call: 362 s before, 358 s after —
  and the new one recovered a whole sentence the old one had simply dropped.

- **Summaries stop repeating themselves.** The output format allowed a list to go on for ever, and the
  instruction to keep it to five items was only ever a request. It is now a limit the model cannot
  exceed, which is what was producing "four decisions, three of them the same sentence".

- **Summaries say more.** Items were capped at five and each one asked to be a single short line; both
  of those were being obeyed faithfully, against the content. The cap is now eight and the length
  limit is gone, with the budget raised first so a long answer in Hebrew or Arabic does not run out of
  room.

### Fixed

- **A long summary is no longer thrown away.** An answer that ran out of room used to be discarded
  whole, which was most likely in the languages that need the most words. What arrived is now kept.

- **The instructions written for the summariser were not the ones it was being given.** Four of them —
  that the transcript is imperfect, to write in its own words, to cover the whole text, and to ignore
  what is clearly mis-transcribed — had been written after real failures and applied to a code path
  that no longer ran. A transcript arriving as hundreds of fragments is now joined into readable prose
  first, which is what those failures were about.

- **Recordings were being quietly degraded on the way into the transcriber.** Reducing the audio to the
  rate the model wants was dropping samples without filtering first, folding high frequencies back
  into the speech band as noise. Outgoing calls were worst affected, because they carry the most of
  your own microphone.

## [2.1.0]

Transcripts learn who was speaking, and CallVault can run on Shizuku instead of its own helper.

### Added

- **A speech model that is both better and about twice as fast.** The Best quality tier is now an
  874 MB model rather than a 574 MB one — and, despite being the larger download, it transcribes a
  call in roughly half the time. The reason is not the model but the maths library underneath it,
  which has a fast path for this model's number format and none at all for the old one. A ten-minute
  call that took about twenty-two minutes takes about eleven.

  The old model has not gone anywhere. It is still offered, as **Best quality, smaller download**,
  and stays the one CallVault starts with, so nothing you have already downloaded stops working or
  needs fetching again. Switching is a choice, in Settings ▸ Transcription &amp; summaries: 300 MB more
  to download and a little more memory while it runs, against half the waiting, every call.

- **Run on Shizuku instead, if you already have it.** CallVault has always started its own
  shell-level helper over ADB, which is why it needs nothing else installed — but it also means
  leaving a debugging switch on. If you already run [Shizuku](https://shizuku.rikka.app/) for other
  apps, CallVault can now borrow its privilege instead: no pairing, no debugging switch, no second
  thing to keep alive. The choice sits at the top of Settings and can be changed at any time.

  It is a genuine trade rather than a free upgrade, so the app is blunt about the cost. Recording
  app calls, resilient recording, recording away from Wi-Fi, speaker names and one-tap update
  installs all need a capture path that only CallVault's own helper can open — under Shizuku they
  are switched off and greyed out with the reason, instead of silently doing nothing. Shizuku also
  has to be started again after every reboot, where CallVault's own helper comes back on its own.

  Switching either way is reversible: the settings a mode cannot honour are turned off when you
  enter it and restored when you leave, so nothing is quietly lost. The switch waits for the new
  helper to actually be serving — and for app-call capture to be armed — before it reports success,
  because a mode change that returns early is a mode change that loses the next call.

- **Who said what.** Each line of a new transcript is attributed to the side that spoke it. The
  attribution is read off the two capture channels *during the call* — the phone records the two
  directions separately before mixing them down — so it costs nothing, needs no extra model, and is
  exact rather than inferred. It applies to calls recorded from this version onwards; a call already
  on the phone cannot be labelled this way, because the information only exists while it is being
  recorded.

- **Names, and one tap to correct them.** Which captured channel carries the other person is a
  detail Android never specifies and every manufacturer decides for itself, so CallVault has to work
  it out — and it will not pretend to be certain. Until it knows, lines read "Speaker A" and
  "Speaker B", and the transcript asks outright: *Which one is you?* One tap names both sides, on
  that transcript and every other one.

  Left alone, it guesses: on a call you placed, the first voice is the person who answered. It waits
  for two calls to agree before saying so, and then still offers to swap. **Your answer always
  wins** — and it can be changed later from "Swap names" on any transcript, because showing your own
  words as the other person's, on a record of a real conversation, is worse than showing no name at
  all.

- **Transcribe in another language, just this once.** The transcription language is pinned rather
  than detected, because auto-detect is worse in a way that is hard to spot — it writes Hebrew in
  Latin letters and merges a whole call into one block. But a pin is one answer for every call, and a
  phone that takes calls in two languages gets it wrong half the time. Turn on **Ask which language
  each time** under Transcription, and tapping Transcribe asks first, with your usual language
  already selected. The answer covers that recording only; your default stays where you left it. Off
  by default, so nothing changes for anyone who takes calls in one language.

- **Summaries know it too.** With the sides known, a summary can say what *you* agreed to and what
  the other person did, instead of describing the call from nowhere.

### Changed

- Copying or sharing a transcript now carries the same speaker names the screen shows, and stays
  neutral for exactly as long as the screen does.

### Fixed

- **App calls record again on phones that route them through the system.** Some phones — Samsung's
  One UI among them — tell every app that a WhatsApp, Telegram or Signal call is "a call in
  progress", exactly as they would for a phone call. CallVault believed them, decided your carrier
  had a call up, and stood aside from the app call you had just started. It now asks which calls
  actually belong to the carrier, so app calls record and a real phone call still takes precedence.

- **A phone call can no longer be mistaken for an app call and left unrecorded.** With app-call
  recording switched on, a call carried over Wi-Fi calling or VoLTE could look enough like an app
  call that neither half of CallVault picked it up. Losing a call is worse than any duplicate
  notification, so that decision now asks the same question.

## [2.0.0]

A major version, because two whole features arrive at once — transcription and summaries. Both run
entirely on the phone, and neither existed in any shipped release before this one.

The release that gives a recording somewhere to live: transcripts, a playback screen, notes, and
search across everything that was ever said — and now a summary of what was said.

### Added

- **Call summaries, written on this phone.** A finished transcript can be turned into a short
  account of the call: what it was about, what was decided, and what anyone said they would do.
  Nothing is uploaded and it works with no network at all, exactly like transcription. The summary
  appears on the recording's own screen, above the transcript.

- **Items that jump into the call.** Where the summary can tell which moment a decision or a
  follow-up belongs to, it puts the time beside it — and tapping that time seeks the player straight
  there. A summary made of jump points is a table of contents for a conversation.

- **Every summary says where it came from.** "Generated from the transcript" sits at the foot of the
  card, next to a button to write it again. A summary is a machine's reading of a machine's
  transcription; when it looks wrong, the transcript is one tap away.

- **The summariser is downloaded, not bundled.** It is a 3.5 GB model, so it is fetched over Wi-Fi
  only, resumes byte-for-byte if it is interrupted, and can be deleted or discarded part-way from
  Settings — which says how much has already arrived rather than offering to start again. Before the
  first download, a dialog states what it costs: the download, about 3.5 GB of memory while it runs,
  roughly a minute or two for a short call, and that it needs a recent phone. Measured on real
  hardware, not estimated.

- **It refuses rather than guesses.** No summary without a finished transcript that has words in it,
  none while a transcription is running — they cannot share the phone — and none at all if the model
  produced something that did not parse. Nothing partial is ever stored: half a call summarised is
  not a summary of the call.

### Added (earlier in this release)

- **Transcription, entirely on this phone.** Recordings can be turned into text by a speech model
  that runs locally — nothing is uploaded, and it works with no network at all. Choose a model in
  Settings by the trade you want: a small download, or the best transcript. Fourteen languages, including Hebrew,
  Arabic, Chinese and Vietnamese, plus **Detect automatically**, which leads the list and is the
  default.

- **Three ways to have it happen.** Transcribe a single call by tapping the button on its row;
  transcribe every call as it ends; or leave it to run at a time you pick, so the work lands
  overnight instead of while you are using the phone. The scheduled option is one line showing the
  time, and tapping it opens a picker.

- **It says what it is doing.** A pill beside the title while a run is going, showing how far
  through it is as a percentage, which recording is in hand, and how many are left. Tapping it opens
  the details and a way to stop. Before a run starts, an estimate of how long it will take, measured
  from how fast *this* phone actually turned out to be rather than a published figure.

- **A warning before the automatic modes**, once, with "don't ask again" — and a Settings switch to
  bring it back if you regret it.

- **Search what was said.** Search across every transcript you have and jump straight to the moment
  in the call. Whole words only.

- **A screen for each recording.** Tapping a call opens it: who it was with, a waveform drawn from
  the actual audio that you can tap or drag to scrub, ten-second skips both ways, and a speed
  control — the thing that makes a ninety-minute call reviewable at all.

- **A note on any recording.** A free-text field for what the call was about, kept separately from
  the transcript because it is the one thing that cannot be regenerated from the audio. Notes are
  deleted with the recording, exactly like transcripts: a note about a private call is as private as
  the call.

- **Playback controls inside the transcript.** Scrub, skip, play and pause without leaving the text,
  and the line being spoken lights up as it plays. Tapping any line plays the call from there.

- **Right-to-left transcripts render correctly.** Each line is judged on its own text, so a call that
  switches language mid-way reads correctly throughout, and the timestamps sit on the correct side.

- **Delete a transcript without deleting the recording**, for when you want the audio but not a
  searchable record of what was said in it.

### Changed

- **Deleting a recording kept in two places now asks which copies.** A card is not a file: a
  recording saved both on the device and in Drive is one row carrying two, so "delete this" was
  ambiguous and answered by guessing — it removed both. The confirmation now offers Both / Device
  only / Drive only, each with its size, and names what will survive. A recording that exists in one
  place is not asked at all.

- **The recording list gives the contact name room to be read.** The source badge moved under the
  play button and the row actions gave up their padding, after names were being cut to four
  characters.

- **Language lists are sorted A–Z** in the reader's own language.

### Fixed

- **Automatic language detection produced empty transcripts, for everyone.** Asking whisper to detect
  the language told it to detect the language *and stop*, so every automatic run returned nothing at
  all. This was the default setting.

- **Stop now actually stops.** Pressing stop left the phone at full CPU until the run finished by
  itself, because the work is one long call that cannot be interrupted from outside. It also left the
  recording marked as failed, and could leave half a transcript behind that looked complete. A stop
  is now a stop: it lands in under a second, keeps nothing partial, and is never reported as an
  error.

- **Transcription was slower than it needed to be, and said nothing while it ran.** The speech model
  ran on every core including the efficiency ones, which made the fast cores wait at every step
  rather than adding speed. And a long run showed a spinning circle and nothing else for minutes,
  which is indistinguishable from being stuck.

- **A background task could keep the phone busy indefinitely.** Preparing waveforms restarted itself
  every time the app came to the foreground, so it began again from the top of the list each time and
  never finished — measurable as sustained CPU use on a phone doing nothing. It now runs once, stands
  aside while a transcription is going, and only prepares the few most recent short recordings.

- **Opening a recording no longer starts playing it**, and leaving the screen stops the audio.
  Playing a private call out loud because a card was tapped is the wrong default, and it continued
  after the screen was closed.

- **The list no longer claims to be empty while it is still loading**, which made a library of sixty
  announce itself as empty for half a second on every launch.

- **Confirmations raised from a recording's screen appear there**, instead of waiting silently and
  ambushing you on the list afterwards.

- **A recording's own screen can be scrolled**, so the controls at the bottom of it can be reached at
  all.

- **"1 minutes"** — estimates now read correctly in every language.

### Under the hood

- **whisper.cpp moves from v1.7.4 (January 2025) to v1.9.3.** Nineteen months of upstream change,
  taken deliberately rather than for tidiness: llama.cpp is being vendored alongside it for
  summarisation, the two share one copy of ggml, and sharing requires them to be contemporaries.
  Anyone reproducing a build needs the submodules at these pins.

- **The speech model now runs on the performance cores only**, which changes how long a run takes.
  A phone's measured speed is therefore discarded when the thread policy changes, rather than being
  averaged away over several runs that would each quote a wrong estimate.

## [1.5.8] - 2026-08-18

### Fixed

- **Recording could stop for good, silently, and nothing said so.** A phone was found with the
  recorder dead: no daemon, no recordings, and a status card still showing nothing wrong. It had
  stayed that way through the app being force-quit *and* a full restart. Every minute CallVault tried
  to bring the recorder back, waited 45 seconds, gave up, and tried the identical thing again — a loop
  it could never escape, because an endpoint to connect to genuinely existed and connecting to it
  simply hung. Three changes, each of which alone would have shortened the outage:
  - After two failed attempts CallVault now stops trusting that connection: it tears it down, rebuilds
    it, and switches Wireless debugging on so there is a second route in. Doing exactly this by hand
    was what revived the affected phone.
  - The check for "is there a way in at all" was wrong in a way that could strand a phone with no
    route back. Having USB debugging switched on was treated as sufficient, but it only keeps
    Android's debug service running — it offers nothing for CallVault to connect *to*.
  - The failure is no longer invisible. Home now says **"Recording is down"** when recovery keeps
    failing, instead of leaving you to discover it. It stays quiet when the recorder is merely idle,
    which is normal and healthy.

- **A phone call could be mistaken for an app call.** Carrier calls are no longer treated as VoIP,
  which could suppress the recording of a real call.

## [1.5.7] - 2026-08-04

### Fixed

- **Retention now deletes what it says it deletes.** "Recordings older than the selected period are
  permanently deleted" was true only of recordings CallVault still had a record of. Measured on a
  phone set to keep one week: the list showed a convincing 64 recordings going back exactly seven
  days, while **131 files had outlived the period** — 8 on the device and 123 in Drive, the oldest by
  48 days. Four separate faults, each of which alone was enough to strand a recording for ever:
  - A delete that failed — Drive offline, a permission lost — still made CallVault forget the file.
    It then existed nowhere in the app: absent from the list, and past the reach of every future
    check. The entry is now kept when the file survives, so the next day's check tries again.
  - The daily check only ever looked at CallVault's own index, so a file missing from it was exempt
    from the retention period no matter how old it got. It now reads the recording folders too.
    Only files CallVault itself named are eligible, and a file whose age cannot be established is
    never deleted — your own audio kept in the same folder is not touched.
  - Changing **Run at** did not move the next check until the current 24-hour period happened to
    elapse. It now takes effect immediately.
  - Google Drive can renumber the account slot inside the folder link it gives out, which silently
    invalidates every saved link — uploads, deletions and folder listings all start failing, and
    re-picking the folder does not repair the ones already saved. They are now repaired
    automatically, so recordings do not become undeletable.
- **The USB-mode warning no longer disappears exactly when it matters.** Locking the screen mid-call
  can stop a recording when USB is set to a data mode, and CallVault warned about it — but only while
  the recorder was ready. Since that setting is one of the things that stops the recorder being
  ready, the warning vanished precisely when it applied. It is now shown either way, and when the
  setting cannot be read at all CallVault says so instead of staying silent.
  - One UI 8's **"Debugging only"** is recognised as a safe mode rather than an unknown one.
  - On phones whose `dumpsys usb` does not report the setting while a safe mode is selected — a
    OnePlus 12 among them — CallVault now reads it from a system property instead, so a correctly
    configured phone is recognised as such rather than staying permanently unknown.
  - Changing the USB mode no longer leaves the setting spinning on "Applying…" for tens of seconds.
    Choosing "Charging only" cuts USB data, and the app was trying to confirm the change over the
    very connection the change had just closed.
- **Hardening:** the background helper now invokes `sh` and `pkill` by absolute path, so its
  behaviour cannot depend on the shell's search path.

### Added

- **Bug reports now include the background helper's own log, and the system's.** Everything the
  recorder helper says goes to the Android log and nowhere else — it runs as a separate process that
  cannot write CallVault's log file — so a debug report showed only the app's half of the story.
  Issue [#18](https://github.com/madkongo/CallVault/issues/18) spent a week there: the log the
  reporter sent was clean end to end, because the failure lived in the half nobody could see.
  - Turning debug logging on now also enlarges Android's log buffer, and restores it when you turn
    logging off. The default holds barely a minute on a busy phone — less time than it takes to
    reproduce a problem and reach Settings to share it.
  - **Share debug logs** attaches a second file with those lines, filtered to CallVault and to the
    Android audio, security and process services, with phone numbers redacted. Other applications'
    lines are not included, and the file says at the top what was collected and what was left out.

## [1.5.6] - 2026-07-31

### Added

- **Choose what CallVault records, for each kind of call.** Phone calls and app calls now each offer
  three settings: record automatically, ask first, or ignore completely.
  - **Phone calls can be switched off entirely** (Settings ▸ Recording ▸ Phone calls). This is what
    "record app calls only" needed: turning the two auto-record toggles off never stopped CallVault
    offering a **Record** button on every single call, which is the nagging the mode is meant to
    avoid.
  - **App calls can ask first** (Settings ▸ General ▸ Experimental ▸ VoIP calls ▸ *Start
    automatically*). A notification names the calling app and offers **Record**; it disappears when
    recording starts or the call ends.
  - Both default to what they did before, so nothing changes until you choose otherwise.
- **Share a recording** from the list, and **select several at once** by holding one down. A
  selection can be shared or deleted together.
- **Deleting several at once asks which copies to remove** when any of them is saved both on the
  device and in Drive, and says what it will keep — "Device only (1 of 2)", "Feroza will be kept —
  only in Drive". A recording you asked to delete and did not get is not something you should have to
  discover for yourself.
- **PayPal alongside Ko-fi** for supporting development. Ko-fi's card payments are unavailable or
  awkward in some countries.
- **The debug log can be read and deleted from Settings ▸ Debug**, and shows its size. Previously it
  was invisible, and clearing it meant switching logging off and on again.

### Fixed

- **An update could install in the middle of a call and cut the recording in two.** Installing over
  the running app kills it, and the recording with it — seen on a real call, where the second half
  came back mislabelled. Updates now wait, including during app calls, which never register as
  telephony calls at all.
- **Nothing checked that your bit rate was one the phone's encoder accepts.** Handed a rate outside
  its range, an encoder can quietly emit audio that decodes to silence — a correctly-sized recording
  that plays as nothing. The rate is now brought inside the supported range, and what the encoder
  accepts is written to the log.

### Changed

- The **Record phone calls** switch groups the incoming and outgoing settings under it, and the
  setup wizard now offers it too — the wizard cannot be re-run, and someone installing CallVault for
  app calls alone wants it on day one.
- The release note is followed once per release by a short note about supporting development.

## [1.5.5] - 2026-07-30

### Fixed

- **VoIP calls on Samsung lost one side of the conversation.** On One UI only one app gets the
  microphone, and when the calling app restarts its own capture ours is silenced — it keeps
  delivering audio, but silent audio, so nothing noticed. CallVault now detects that and takes the
  microphone back. Measured on a Galaxy S24 FE: the longest silent gap fell from 8 seconds to 1.5.
- **Resilient recording sounded crackly on some phones.** It held back far too little audio while the
  system was still writing it, so partly-written sound was being read. Inaudible on some devices and
  constant on others.
- **Recording could stall and stay stalled.** A second connection path could hang with no timeout,
  freezing every other connection attempt behind it. Both paths are now bounded.
- The setup wizard offered no **24 kbps** option — the recommended setting, and the default — so it
  displayed 8 kbps instead and writing that back quietly downgraded recordings.

### Added

- **Settings opens as a panel** over the app instead of replacing it, so closing it is instant.
- **Settings is grouped**: a General section, and sub-sections throughout, each collapsed on entry so
  the screen is a short list rather than everything at once.
- **Recordings show when the call happened and how long it lasted** — "Yesterday 14:30 · 12:41" —
  replacing a timestamp too cramped to read.
- The wizard now asks about **resilient recording**, **VoIP recording** and **update checking**, which
  had shipped without ever being offered during setup.

## [1.5.4] - 2026-07-30

### Fixed

- **Recording could stop silently until the app was restarted.** A connect to the recorder that was
  interrupted mid-handshake could park forever, because the ADB library's connect has no timeout —
  and it parked holding the locks every other ADB operation needs. A keep-alive latch then meant the
  watchdog never tried again, so recording stayed off with nothing on screen to say so. The handshake
  and the relaunch are both bounded now, and the app recovers on its own.

### Added

- **Choose when recordings upload to Drive** — immediately, daily or weekly, under
  Settings ▸ Storage. The schedule already worked, but its picker only existed in the setup wizard,
  which cannot be re-run ([#20](https://github.com/madkongo/CallVault/issues/20)).
- **Retention moved into Storage** as a sub-section, next to the upload schedule.

## [1.5.3] — 2026-07-29

### Added
- **The status card now tells you whether recording actually works.** Until now it reported that the
  app was ready — that the pieces were connected — which is not the same as knowing a call came out
  the other end. It now reports what your real calls proved: when recording was last verified, and,
  when something went wrong, what went wrong. An empty recording, a recorder that stopped mid-call,
  an app call where only your side came through: each says so plainly instead of leaving you to find
  out weeks later.
- **Calls CallVault never saw are caught too.** A sweep of the phone's own call log finds answered
  calls that produced no recording, so a setup that quietly stopped working is surfaced by the next
  call rather than by the one you needed. Where the cause is something you can fix — no recording
  folder, Developer options switched off, a permission lost to an update — it names that cause
  instead of reporting an unexplained gap.
- **Brazilian Portuguese.** CallVault is now available in Português (Brasil), selectable under
  Settings ▸ Visual settings ▸ Language.

### Fixed
- **Every other language was behind, and now none of them are.** German, Spanish, French, Hungarian,
  Italian, Polish, Russian, Vietnamese and Chinese were each missing dozens of strings, which
  rendered in English inside an otherwise translated screen — including the whole USB-debugging
  section and the VoIP messages. All ten languages are now complete, and the build refuses to
  produce a release if a language falls behind again.
- **A recording deletion that never happened is no longer reported as success.** When the storage
  provider refused a delete, CallVault carried on as though the file were gone.
- **A misleading log line** claimed recordings always went through scrcpy, which sent bug-report
  troubleshooting down the wrong path. It now names the capture route actually taken.

## [1.5.2] — 2026-07-28

### Fixed
- **Google Drive kept announcing calls it had already saved, sometimes an hour or more after they
  ended.** Every failed copy started over with a brand-new file in your cloud folder rather than
  recognising the one already there, and it never stopped trying: one recording had been re-uploading
  for a day, leaving a second, half-finished copy of the call beside the good one. A copy now sees a
  recording that is already up there and does nothing at all.
- **A copy cut short can no longer be mistaken for a finished one.** Android kills long uploads that
  run in the background; the recording is now written under a temporary name and only takes its real
  name once every byte has arrived. A half-finished copy left by an older version is replaced.
- **A recording that cannot be copied now tells you.** After ten attempts CallVault stops and shows a
  notification, keeping the recording on your device, instead of retrying silently for days. An empty
  recording is never uploaded as though it were a saved call.
- **The scheduled cloud sweep now matches the cadence you picked.** Leaving the setup wizard without
  finishing it could strand a daily or weekly sweep, which then uploaded in batches alongside the
  per-call copy.

## [1.5.1] — 2026-07-27

### Fixed
- **Switching USB debugging on now switches Wireless debugging off straight away**, instead of waiting
  for the next time CallVault happened to re-check. The reverse already worked; this makes both
  directions immediate.

### Added
- **If you switch Wireless debugging on while it isn't needed, CallVault switches it back off** — and
  now tells you why, in a dismissible notification, rather than silently undoing what you just did.
  CallVault can tell its own changes from yours, so it never fights its own start-up, and it only does
  this when Wireless debugging is genuinely redundant: USB debugging is covering the connection *and*
  the helper is already running.

## [1.5.0] — 2026-07-27

The headline: **you can now switch Wireless debugging off** — by turning on USB debugging instead.

### Added
- **USB debugging is now offered in the app**, under Settings → Experimental and in the setup
  checklist, marked *Recommended*. Turning it on is what lets CallVault switch **Wireless debugging
  off** and keep it off. No cable is needed, and unlike Wireless debugging it opens **no network port**,
  so it is the better of the two to leave enabled. It is genuinely optional — recording works either way.

### Fixed
- **CallVault could be left unable to record after you turned USB debugging off.** With USB debugging
  on, CallVault switches Wireless debugging off; if you then turned USB debugging back off, *both* were
  off, Android stopped its debugging service, and CallVault's helper went with it — silently, until a
  call was missed. It cost a real call: the helper needed 18 seconds to come back and the call lasted
  15. CallVault now notices immediately and switches Wireless debugging back on.

### Note
- Running with **neither** switch enabled is not possible without root: Android's debugging service
  does not exist without one of them, and a helper started through it is stopped along with it. This is
  the same limit Shizuku hits — its maintainer describes it as "work as intended… nothing we can do".

## [1.4.9] — 2026-07-26

### Fixed
- **The start-up loop from 1.4.8 could still happen** if you had "Record without Wi-Fi" switched on and
  USB debugging off. 1.4.8 assumed that option kept Android's debugging service alive so Wireless
  debugging could be switched off safely. It does not — the option saves a setting rather than holding
  a live connection, so switching Wireless debugging off still restarted the service and stopped
  CallVault's helper, and the loop returned. CallVault now keeps Wireless debugging on unless USB
  debugging is enabled, which is the only thing measured to hold the service open.

### Note
- This means most people will see Wireless debugging stay on while CallVault is ready, with the
  notification explaining why. Switching it off again for "Record without Wi-Fi" users needs a
  different approach and is being worked on.

## [1.4.8] — 2026-07-26

The headline: **CallVault now becomes ready reliably on phones where Wireless debugging is the only
way in** — found on a Samsung, and it turned out to affect the app everywhere, just invisibly.

### Fixed
- **CallVault could sit flipping Wireless debugging on and off without ever becoming ready.** Android's
  debugging service shuts down when its last connection is removed, and CallVault's background helper
  runs inside it — so switching Wireless debugging off right after starting the helper killed the
  helper, which restarted it, which switched it off again. On a Galaxy S24 FE this looped six times
  over two minutes and app-call recording could not arm at all. CallVault now leaves Wireless debugging
  on when it is the only way in, and says so in its notification, pointing at the two settings
  ("Record without Wi-Fi", or USB debugging) that let it be switched off again.
- **An app call could produce a failure notification even though it recorded perfectly.** On Samsung a
  WhatsApp call also raises the phone's call state, so CallVault started a *second*, carrier-style
  recording for the same call. That one captured nothing, was saved under an unrelated contact's name
  taken from the call log, and its empty file raised an error — while the real recording was fine. The
  carrier path now stands down when an app call is already being recorded.
- **App calls could be labelled with the wrong app entirely.** On Samsung a WhatsApp call reports the
  system as the owner of the audio, so recordings were named after *Device maintenance* and shown with
  its battery icon. CallVault now ignores the system and uses the calling app's own audio.

### Note
- **Resilient recording is not confirmed working on One UI.** Its audio handoff is rejected on that
  device. It fails safely — the call is still recorded through the normal path — but the extra
  protection is not active there. Under investigation.
- The README now carries a **tested-devices table** and a short **roadmap**.

## [1.4.7] — 2026-07-26

The headline: **CallVault can now record app calls (VoIP)** — WhatsApp, Signal, Telegram — both
sides of the conversation. Opt in under Settings → Experimental → VoIP calls.

### Added
- **Recording app calls — VoIP (opt-in, experimental).** Until now CallVault only recorded carrier phone
  calls; a call placed inside a messaging app could not be captured at all without root. It now can be,
  and it records **both sides** — the other person as well as you — as a normal recording that appears
  in the list and plays like any other.
  - **Off by default.** Enable under **Settings → Experimental → VoIP calls**. Turning it on asks you
    to confirm first: recording app calls is more tightly regulated than recording phone calls, and in
    many places every participant has to agree beforehand.
  - Verified working with **WhatsApp, Signal and Telegram**. It is genuinely experimental — an app can
    block recording, and that cannot be known until a call is under way. If only your side was
    captured, CallVault tells you so rather than leaving you to discover it later.
  - Recordings are named `…_voip-<App>[_<contact>]` and show the **calling app's icon** in the list.
  - Carrier Wi-Fi calling (VoWiFi/VoLTE) is **not** covered by this — it works differently and is out
    of reach by this route.
- **The "What's new" note now covers the last three releases**, each labelled with its version, instead
  of introducing one feature and leaving the rest unmentioned. It scrolls, and appears once per update.

### Fixed
- **VoIP recordings could be attributed to the wrong app.** A Telegram call was labelled as WhatsApp,
  and later as Google, because the app was identified by scanning notifications. The app is now taken
  from the audio stream being recorded, which cannot belong to anyone else.
- **Contact names were missing for some apps.** Telegram publishes the contact in a different field
  from WhatsApp, so its calls came out unnamed.
- **Calls with no contact name showed no app icon** — a Signal call saved as `…_voip_Signal` was read
  as a call with someone *named* "Signal", losing the app badge.

### Note
- Contact names for app calls come from the calling app's own call notification, which is the only
  place Android exposes them. If notifications are turned off for that app, its recordings are saved
  correctly but without a name — Settings now says so.
- The VoIP feature's text is currently English-only.

## [1.4.6] — 2026-07-26

The headline: **recording is now resistant to the background helper being stopped mid-call** — opt in under Settings → Reliability.

### Added
- **Resilient recording (opt-in).** Until now, the background helper held the microphone and did the
  encoding for the whole call — so if Android stopped it part-way through, the recording stopped with
  it and you were left with a half-length file. With this on, the helper only *starts* the capture and
  then hands it to CallVault itself, which keeps it and does the encoding. The helper can then be
  killed at any point mid-call and the recording simply carries on to the end.
  - **Off by default**, and turning it off restores exactly the previous behaviour. Enable it under
    **Settings → Reliability**, or from the one-time note shown after updating.
  - It doesn't change how a recording *starts*, so it complements the "Charging only" USB fix from
    1.4.5 rather than replacing it.

### Fixed
- **A call could occasionally not record at all.** When starting a recording, CallVault read a USB
  setting over its ADB connection with no time limit. Normally that is instant, but if the connection
  had gone half-dead the read never returned, and the recording never started — leaving an empty file.
  It is now capped at 1.5 seconds and falls back to the last known value. This affected every
  recording, not just the new opt-in.
- **The "Voice performance" audio source now uses the fast direct path.** It was matched against a
  source name that doesn't exist, so it silently fell back to the slower scrcpy path.

### Note
- CallVault now ships a small native library and therefore requires a **64-bit ARM device**
  (`arm64-v8a`) — effectively every phone running Android 11 or newer.

## [1.4.5] — 2026-07-24

The headline: **recording no longer stops if you lock the screen during a call** — on phones where it did.

### Added
- **Keep recording when the screen locks.** On many phones (OnePlus, Xiaomi, Samsung…), locking the
  screen during a call restarts the USB connection, which was killing the recorder mid-call. CallVault
  can now set your phone's **Default USB Configuration to "Charging only"** from inside the app, which
  prevents it — no digging through system menus.
  - A new **Settings → Reliability** section lets you pick the USB mode (Charging only is recommended)
    and holds the off-Wi-Fi recording option too.
  - A **setup step** offers the one-tap fix during onboarding.
  - If USB is on a data mode, the **Home screen** and the **recorder notification** show a gentle
    "locking the screen may stop recording — tap to fix" prompt.
  - Note: with "Charging only", plugging into a PC defaults to charging — pick "File transfer" manually
    when you actually want to move files.

## [1.4.4] — 2026-07-24

### Fixed
- **Call audio quality restored at the same bitrate — the far party is clear again.** Recording captured
  the call in stereo (your side on one channel, the other person's on the other) and encoded it as
  stereo, which split the bitrate and starved each side — so the **other party** sounded noticeably
  worse at the default 24 kbps. Calls are mono content, so CallVault now downmixes to a single channel
  and gives the whole bitrate to the voice. Same setting, much better quality.
- **No false "recording paused" warning while recording actually works.** The post-update permission
  banner now only appears when a call genuinely couldn't be recorded (the recorder isn't running), not
  while it's warm and recording normally — and CallVault keeps quietly restoring the permission in the
  background.

## [1.4.3] — 2026-07-24

### Fixed
- **No more false "recording paused" warning after an update.** When an update dropped a permission
  but recording kept working (the recorder was still running), CallVault showed an alarming
  "paused after update" banner anyway. It now **silently restores the permission** over the
  connection that's already open — no action, no reinstall — and only shows a (reworded, honest)
  prompt when it genuinely can't, telling you it may still be working and how to keep it that way.

## [1.4.2] — 2026-07-24

### Added
- **Support development.** An optional "♥ Support" button next to the app title on Home, and a
  matching row in Settings → About, open the maintainer's Ko-fi page in your browser. Entirely
  optional — CallVault stays fully free and open source.

### Fixed
- **The "What's new: off-Wi-Fi recording" note no longer pops up after every update.** It's a
  one-time introduction now — shown once, then never again (a small "updated to …" banner still
  confirms an update landed).

## [1.4.1] — 2026-07-24

A focused fix for a problem some people hit after updating to 1.4.0.

### Fixed
- **Recording no longer breaks after updating without a reinstall.** When CallVault was updated in place
  (e.g. via Obtainium or a sideloaded APK), Android could quietly drop a permission the app needs to run
  the recorder — leaving recording dead until a full clean reinstall. CallVault now heals this itself:
  right after an update it reconnects over any still-open channel and restores the permission
  automatically. If it can't (nothing to reconnect through), the Home screen shows a clear
  **"Recording paused after update"** banner — tap it and turn Wireless debugging on once, and recording
  restores itself. **No reinstall needed.**

## [1.4.0] — 2026-07-23

The headline: **record calls even without Wi-Fi**, plus a much faster, more reliable recorder.

### Added
- **Offline recording (opt-in) — record with no Wi-Fi.** A new option (Settings → Debug → "Offline
  recording") lets CallVault capture calls even when you're not on a Wi-Fi network — for the important
  call you get on the road. It's **off by default** and shows a short security note when you turn it on,
  because it opens a local debugging port on your own device. You can also enable it straight from the
  "What's new" note after updating.
- **The recorder stays warm and comes back fast.** CallVault now keeps its privileged recorder ready and
  relaunches it within a few seconds when the system reclaims it — so a call after your phone has been
  idle is captured almost immediately instead of after a long "starting up" wait.

### Changed
- **New audio-capture engine.** Calls are recorded through a direct on-device audio path instead of the
  previous screen-mirroring helper. Capture begins from the first moment (no clipped beginnings), the
  daemon boots faster, and the app has fewer moving parts. (Falls back to the old path automatically if a
  device can't use the new one.)
- **One clear "ready to record" notification** instead of the occasional duplicates.

### Fixed
- **No more Wireless-Debugging notification flapping** on and off while idle.
- **Recovery after the system reclaims the recorder is now seconds, not up to a minute** — the old
  behaviour left "starting up" showing long after recording was actually ready.

## [1.3.1] — 2026-07-22

A reliability release for recordings saved to cloud folders (e.g. Google Drive), based on field reports.

### Fixed
- **Recordings to a Google Drive folder no longer fail or vanish.** Some storage providers (Google
  Drive, and other cloud/synced folders) reject the read-write mode the recorder needs, and report a
  file's size as 0 immediately after writing (their upload is asynchronous). This caused recordings to
  either fail to start (`Unsupported mode: rw`) or be **falsely detected as empty and deleted**.
  CallVault now records into on-device storage first and copies the finished file into such folders,
  and it trusts the actual captured size instead of the provider's delayed report.
- **Honest error messages.** A storage failure is no longer mislabeled as "ADB connection failed".

### Added
- **Cloud folders are blocked as the recording folder.** Picking Google Drive / OneDrive / Dropbox as
  the *device* recording folder is now refused with guidance to choose on-device storage — use the
  **Google Drive backup** option for cloud copies instead. Any existing cloud recording folder now
  shows a warning in Settings so it's no longer mistaken for local storage.

## [1.3.0] — 2026-07-21

The headline feature: **in-app updates**. CallVault can now tell you when a new version is out and
install it for you, without hunting for the APK on GitHub.

### Added
- **In-app updater (manual).** CallVault checks GitHub daily (and when you open the app) for a new
  release. When one is available you get a notification and an **Update** banner on the Home screen;
  tap it and CallVault downloads, verifies, and installs the update itself, then reopens on the new
  version and confirms with an "updated" banner + notification. No more manually downloading APKs.
  - The download is **resumable** — a slow or flaky connection resumes where it left off instead of
    restarting the ~80 MB file.
  - Every update is **signature-pinned**: the downloaded APK is checked against CallVault's release
    certificate (and must be a genuinely newer build) before anything is installed.
  - The install also re-grants the permission an app update otherwise drops, so recording keeps
    working seamlessly across updates.
  - A **"Check for updates"** toggle (Settings → Updates, on by default) turns the checks off if you
    prefer to update manually.

### Notes
- Installing is always an explicit choice — CallVault never installs an update on its own.
- Distribution is still sideload/F-Droid/Obtainium; the in-app updater is an added convenience for
  GitHub releases, not a replacement.

## [1.2.3] — 2026-07-19

### Fixed
- **Filenames no longer lose the caller for unsaved numbers.** With a file-name template using
  `{contact_name}`, calls from numbers not saved in your contacts produced a name with an empty
  contact segment — no way to tell who the recording was from. The placeholder now falls back to
  the **phone number itself** when there is no saved contact (and it's not voicemail). If your
  template already includes `{phone_number}`, the fallback stays empty so the number isn't
  written twice.

## [1.2.2] — 2026-07-19

A field-report fix release: voicemail calls get their proper name, and the app now tells the truth
when recording can't work instead of pretending everything is fine.

### Fixed
- **Voicemail calls are now labeled correctly.** Carrier voicemail short codes (e.g. `123` in
  France) were being "standardized" into an invalid international number (`+33123`), which broke
  contact-name resolution — and voicemail isn't a real contact anyway, so lookups always came up
  empty. Short codes now keep their raw form, and calls to the carrier voicemail number are labeled
  with a localized **"Voicemail"** name in file names and the recordings list.
- **No more false "Ready to record" while Developer options is off.** If Developer options is
  disabled (e.g. after an OS update or manual toggle), the recorder daemon cannot survive and every
  "recording" comes out empty — but the Home screen still showed green. It now shows a clear red
  **"Developer options is off"** status explaining what to re-enable.
- **Empty recordings are no longer saved as if they succeeded.** A 0-byte file (daemon died before
  capture started) used to be cataloged, copied to Drive, and shown as an unplayable entry
  ("Can't read this file"). It is now deleted and reported with an error notification instead.
- **You are warned during the call if recording silently stops.** The app now watches the recorder
  daemon while a recording is live and immediately notifies **"this call is NOT being recorded"**
  if the daemon dies mid-call, instead of discovering the loss after hanging up.
- **Post-reboot and startup notifications are now translated.** The "Ready to record calls /
  Listening for calls after restart" notification (and the boot-time "Preparing call recorder…")
  were hardcoded in English; they now follow the app language like everything else.

### Internal
- Cross-country detection is preserved for invalid/foreign numbers (the ignore-cross-country
  auto-record rules keep working for them).
- The unit-test harness (JUnit/Robolectric) now lives on `main`, with tests covering the number
  enrichment, voicemail matching, file-name fallback, and Developer-options detection.

## [1.2.1] — 2026-06-26

A localization release: every shipped language is now fully translated, fixing screens that
appeared in English even when the rest of the app was localized.

### Fixed
- **Onboarding and main screens now follow the selected language.** The disclaimer/first page, the
  permissions and setup wizard, and the home screen (recordings list + status) previously fell back to
  English for many strings — most visibly the **first page stayed English** even with a French
  device/app language. All shipped locales (fr, de, es, it, hu, pl, ru, vi, zh-rCN) are now at **100%
  coverage** (289 UI strings each).
- **Recorder & pairing notifications are now translated.** The cold-start "Call recorder starting up…
  / Ready to record calls" status and the wireless-debugging pairing notifications were hardcoded in
  English; they are now string resources and localized in every language (using each locale's official
  Android wording for "Wireless debugging").

### Changed
- **Translation coverage is now enforced at build time.** Lint treats `MissingTranslation` and
  `ExtraTranslation` as errors, so a new untranslated string can no longer ship silently.

### Internal
- Hardened two notification posts (`DebugNotificationHelper`, `RecorderReadinessNotifier`) with an
  explicit `POST_NOTIFICATIONS` check, resolving the corresponding `MissingPermission` lint errors.

## [1.2.0] — 2026-06-25

A reliability release focused on **recording the first call after a reboot**, plus a rebuilt,
user-facing debug/bug-report flow and an audio default better suited to voice.

### Added
- **Debug section (always visible).** Settings now has a simple **Debug** section: turn on diagnostic
  logging, see an **"ON" reminder** (in-app warning + a persistent notification) so you don't leave it
  running, and **Share debug logs** in one tap via the system share-sheet to send a bug report. Logs
  are phone-number **redacted**.
- **24 kbps audio bit rate**, flagged **Recommended** and now the **default** for Opus — plenty for
  intelligible voice; higher rates only inflate file size.

### Changed
- **Removed the hidden "Developer Options"** (the 7-tap unlock, test-call simulator, and the
  redaction-off "Debug mode"). Log **redaction is now always on** and cannot be turned off.
- After a reboot **or an app update** the app briefly shows **"Call recorder starting up…"**, flipping
  to **"Ready to record calls"** once recording is actually possible — so you know when a call will be
  captured. Only appears while the recorder daemon is cold (nothing shown when it's already warm).

### Fixed
- **First call after a reboot now records.** A new bounded post-boot **live call-state listener**
  detects calls in real time instead of relying on the system `PHONE_STATE` broadcast, which on a
  freshly-booted device could arrive **~9 seconds late** — after the call had already ended.
- **Faster recorder warm-up after boot** (~5 s vs ~15 s): trimmed a redundant Wireless-Debugging wait
  and skip the stale-daemon scan in the first 90 s after boot (a reboot already cleared any daemon).
- **Daemon cold-start no longer over-waits.** The launcher returns the instant the daemon's binder
  arrives instead of blocking out the full keep-alive window, recovering calls that were previously
  aborted 1–3 s too late.
- **Redaction can no longer be left disabled.** A leftover developer "Debug mode" flag could keep real
  phone numbers in shared logs; redaction is now unconditional.
- **Number-less recordings rename correctly.** The end-of-call CallLog rename now uses
  `DocumentsContract.renameDocument` (the previous call threw on single-document SAF URIs), so files
  get the contact/number in their name.

## [1.1.1] — unreleased

A stability + features release built on top of v1.1.0. It keeps v1.1.0's proven on-demand
Wireless-Debugging behaviour (the daemon "keep-alive" experiment that made Wireless Debugging
repeatedly turn itself on was **not** included) and adds the safe fixes plus new settings.

### Added
- **Retention / auto-delete.** Automatically delete recordings older than a chosen period
  (Daily / Weekly / Bi-weekly / Monthly, or Keep forever). Set **one period for both device & cloud,
  or a separate period for each**. A daily background sweep runs at a **time you choose**, anchored to
  the **device's local time zone** (re-anchored automatically when you change time zone). Defaults to
  off; enabling it asks for confirmation.

### Changed
- **Settings reorganised.** "Recording & storage" is now **two separate sections** — **Recording**
  (filename template, auto-record rules) and **Storage** (target, device folder, Drive folder).
- **Accordion settings.** Sections open **one at a time** (Recording open by default); opening one
  collapses the others.

### Fixed
- **Phantom Drive recordings** no longer appear in the Home list — the list is now backed by a
  standalone on-device catalog instead of Drive's stale index.
- **Folder pickers** now open at their own currently-selected folder (best-effort; OEM file pickers
  may still ignore the hint).
- **Onboarding no longer skips the ADB step** after a reinstall (Auto Backup disabled), plus clearer
  guidance for the OEM per-app battery mode (e.g. OxygenOS "Allow background activity").
- **Stuck microphone** fixed: recording start is aborted if the call ends during daemon cold-start.

### Performance
- Faster scrcpy socket connect (tighter polling).

### Security / internal
- Removed the exported debug-only broadcast receivers used during development.

## [1.1.0] — 2026-06-11

Complete visual redesign ("Signal" theme) plus UX polish: setup wizard, Home screen with in-app
playback and filters, smoother Wireless-Debugging pairing. See the
[v1.1.0 release](https://github.com/madkongo/CallVault/releases/tag/v1.1.0).
