# BabApps #101: Play Protect "harmful", the "Android Debug" key, v3 rotation and developer verification

📐 RESEARCH — 2026-12-09. Nothing signed, rotated, registered or installed. The keystore was not opened.
Sources: Google/AOSP pages, `apksigner 36.0.0 --help` (help text only), our code on `main` and `release/2.5.2`,
GitHub issues of other sideloaded apps, and our memory notes. Every "we infer" is marked as such.

## 0. The answer in short

- **No evidence the key's name causes the "harmful" verdict.** Two facts point the other way. (1) In v1.3.0 the
  warning went away when we moved from debuggable builds to release builds, **with the same key** (memory
  `release-build-signing`). (2) In #101 itself, earlier test builds with the same key, permissions and build type got
  no warning; only 2.5.1-shell2 did. Other GitHub apps signed with their own proper keys got the same
  "Harmful app blocked" in Nov–Dec 2026 (§1.4).
- **The strongest pattern in other apps is the self-updater**: `REQUEST_INSTALL_PACKAGES` + an in-app APK
  downloader. CallVault has both, plus a silent shell `pm install` path. That is a **hypothesis** for us, not a proof.
- **Rotating the key (v3 lineage) will not by itself stop Play Protect.** It is still worth doing for three other
  reasons: 4pda's complaint, Play's own "signed in debug mode" rule (which Google may also apply to registration),
  and a clean key for developer verification. But **v1/v2 blocks will still be signed by the old "Android Debug" key**
  (§2.2), so tools that read v1 (SAI, some forum checkers) still show "CN=Android Debug".
- **Developer verification (registration) is the deadline-driven item.** It goes global from **January 2027**
  (Google, via Android Authority 2026-11-19). An unregistered CallVault then cannot be installed **or updated**
  without the 24-hour "advanced flow". Google does not say registration changes Play Protect verdicts.
- **New risk found for 2.5.2 (not yet published):** it adds a `NotificationListenerService` that we switch on
  through `WRITE_SECURE_SETTINGS`. Play Protect's *enhanced fraud protection* blocks internet-sideloaded apps that
  declare `NOTIFICATION_LISTENER` ("App blocked to protect your device") in 185 markets (§1.2). Check this before
  2.5.2 is published.

## 1. Why does Play Protect flag CallVault? Each factor, with evidence

### 1.0 What was actually shown
- #101 says "Play Protect 'harmful app' warning", @Rdheya, Pixel 8, Android 17, test build 2.5.1-shell2 (#93).
- **The exact dialog text was never recorded.** #93's report and comments mention no Play Protect text; the one
  screenshot is the "Microphone in use by Shell" screen. The Telegram logs in the repo have no Play Protect text.
- That matters: Google has **seven different warnings**, with different causes and remedies
  ([dev guidance](https://developers.google.com/android/play-protect/warning-dev-guidance)):

| Dialog | Cause (Google) | Appeal helps? |
|---|---|---|
| **Harmful app blocked** | Classified as a PHA (malware / mobile unwanted software) | Yes |
| **App blocked to protect your device** | Internet-sideloaded app declaring RECEIVE_SMS, READ_SMS, NOTIFICATION_LISTENER or ACCESSIBILITY | Policy, not a verdict |
| App scan recommended / "hasn't seen this app before" | Unknown app, scanned at install | No; goes away as the app becomes known |
| Send app for security check / "unknown to Play Protect" | Unknown app | **No** (page says an appeal won't remove it) |
| Deceptive accessibility tool | `isAccessibilityTool="true"` misused | n/a for us |
| Compatibility too low | targetSdk too old | n/a (we target 36) |

  Our own earlier note (`in-app-downgrade-research`) recorded "App scan recommended" on the OP9, which is the
  harmless unknown-app prompt, not a verdict.

### 1.1 The debug-subject certificate (`CN=Android Debug`, SHA-256 c875ffd0…285ea)
- Our key is **unique** (this Mac's generated debug keystore, now separated, see `release-build-signing`). It is
  **not** the public AOSP test key that the "Lately" project shipped (§1.4), which anyone can sign with.
- **No Google page says Play Protect scores the certificate's subject.** Google only says app stores refuse
  debug-signed apps for publishing ([Sign your app](https://developer.android.com/studio/publish/app-signing)).
  Play Console's "signed in debug mode" refusal is reported to key on the subject (community reports, e.g.
  [JetNote #160](https://www.github.com/City-Zouitel/JetNote/issues/160)); not Google-documented.
- Evidence against it as *the* cause: same key, warning gone after leaving debuggable builds (v1.3.0, 2026-07);
  same key, no warning for 2.5.0.1-wifi45 / rc4; Syncthing-Fork (F-Droid key) and Free My TV (own key
  `CN=Free My TV`) still got "Harmful app blocked" (§1.4).
- A third-party guide claims a debug or freshly made key makes warnings "more likely" (ptkd.com); not Google.
- **Verdict:** unproven as a Play Protect trigger. It **is** a real problem for 4pda trust and possibly for
  registration (§3).

### 1.2 Behaviour and permissions (checked in the manifests, not from memory)
- `main` declares: `REQUEST_INSTALL_PACKAGES`, `WRITE_SECURE_SETTINGS`, `READ_CALL_LOG`, `READ_PHONE_STATE`,
  `PROCESS_OUTGOING_CALLS`, `READ_CONTACTS`, `SYSTEM_ALERT_WINDOW`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`,
  boot, FGS special-use/data-sync, internet, notifications.
- **CallVault itself declares neither `RECORD_AUDIO` nor an `AccessibilityService`** (on `main` and on
  `release/2.5.2`). Recording runs in a shell-uid (2000) process we start over our embedded ADB client. So the
  accessibility trigger in the table does not apply.
- `release/2.5.2` **adds** `VoipRingListenerService` (`BIND_NOTIFICATION_LISTENER_SERVICE`, item 113), switched on
  through `WRITE_SECURE_SETTINGS` without a user-facing screen. Two Google rules touch this:
  - Enhanced fraud protection blocks installs from browsers, messaging apps and file managers of apps that
    declare NOTIFICATION_LISTENER ([dev guidance](https://developers.google.com/android/play-protect/warning-dev-guidance)).
    It is live in **185 markets, 2.8 billion devices** ([Google, 2026-02-19](https://blog.google/security/keeping-google-play-android-app-ecosystem-safe-2025/)).
    Malaysia joined in April 2026 ([Google MY](https://blog.google/intl/en-my/company-news/technology/google-launches-enhanced-protection-in-google/)).
  - "Apps that interact with other apps or the device without explicit user consent are disallowed" (same page,
    accessibility/notification rules). Enabling a listener silently is close to this wording.
  - **We infer** (not tested): a fresh 2.5.2 download from GitHub in a browser may get "App blocked to protect your
    device". Whether our in-app updater counts as an "internet-sideloading source" is not documented.
- PHA categories that our mechanism resembles ([PHA categories](https://developers.google.com/android/play-protect/phacategories)):
  - **Elevated privilege abuse**: "breaking the app sandbox, gaining elevated privileges". We pair with Wireless
    debugging, run a shell-uid daemon and self-grant `WRITE_SECURE_SETTINGS`.
  - **Spyware** lists "Recording audio or recording calls made to the phone" as an example (in the
    without-consent context).
  - **Hostile downloader**: code that downloads other apps. Our updater downloads APKs, but only our own.
  - Google: "user-wanted" apps (rooting, development features) are warned about **once** and then left alone
    ([PHA page](https://developers.google.com/android/play-protect/potentially-harmful-applications)).
- **The self-updater is the pattern other projects found** (§1.4): EdgeDeck removed `REQUEST_INSTALL_PACKAGES`,
  FileProvider and its downloader, and v0.2.1 installed cleanly; Mandacaru's author blamed the same permission.

### 1.3 Sideloaded distribution and the per-build verdict
- Play Protect scans sideloaded apps at install and in its daily scan
  ([help](https://support.google.com/android/answer/2812853)). Each new test build is a new file hash nobody has seen.
  Our pre-releases have 34–645 downloads each, against 5,839 for v2.5.1 (GitHub API, 2026-12-09).
- Verdicts change per build and over time: REX Player 5.5.0 was blocked, then installed with no warning later the
  same week; Syncthing-Fork 2.1.1.0 cleared after a re-scan (§1.4). Our #101 fits that: one build flagged, its
  neighbours not.

### 1.4 Other sideloaded apps that hit "Harmful app blocked" (Oct–Dec 2026)
| App (issue) | Key | What they found / did |
|---|---|---|
| [EdgeDeck #5](https://github.com/notsogood1/EdgeDeck/issues/5) | own | Removed self-install (REQUEST_INSTALL_PACKAGES, FileProvider, downloader) → clean in v0.2.1 |
| [Mandacaru #94](https://github.com/jvsena42/mandacaru/issues/94) | own | Author blamed REQUEST_INSTALL_PACKAGES for in-app update, removed it |
| [Lately #53](https://github.com/Mitovoid-AI/lately/issues/53) | **public** AOSP debug key | Suspects both the public debug key and the self-updater; moving to Play |
| [Free My TV #611](https://github.com/simbasjungles/free-my-tv/issues/611) | own (`CN=Free My TV`) | 1.5 clean, 2.0 flagged, same key and no new dangerous permission; owner filing an appeal |
| [REX Player #476](https://github.com/mpvRex/REX-Player/issues/476) | own | Pixel 7, Android 17; cleared by itself later |
| [android-as-proxy-2 #22](https://github.com/burbilog/android-as-proxy-2/issues/22) | own | Has an updater; exact text not captured (same gap as ours) |
| [Syncthing-Fork](https://forum.syncthing.net/t/google-play-protect-detects-syncthing-fork-v2-1-1-0-as-harmful-app/26800) | F-Droid | Cleared after a re-scan, 2026-06 |
| [ringo-focus #5](https://github.com/amir-homous/ringo-focus/issues/5) | debug (CI) | Open |

No case was found where *rotating the key* cleared the verdict.

### 1.5 Android 2026 developer verification
- Not the cause of this warning: since 2026-09-30 it is enforced only for **participating stores** (Google Play,
  Galaxy Store, HONOR, OPPO, Transsion, vivo, Xiaomi) in **Brazil, Indonesia, Singapore, Thailand**. "If users
  sideload your app directly, these new verification requirements won't apply to your app yet"
  ([FAQ](https://developer.android.com/developer-verification/guides/faq), updated 2026-07-15).
- **Global from January 2027**, widening to all countries and install sources "over several months"
  ([Android Authority, 2026-11-19](https://www.androidauthority.com/android-sideloading-rules-developer-verification-global-3737188/);
  [Help Net Security, 2026-11-20](https://www.helpnetsecurity.com/2026/11/20/android-developer-verification-power-users/)).
  Some reports cite 2027-03-01 for full enforcement; not on a Google page we read.
- Applies to certified devices on **Android 8+**, delivered through Google Play services (FAQ, updated 2026-11-10).
- Unregistered app: install **and update** fail unless the user turned on the advanced flow (developer options,
  "not being coached" check, restart, **24-hour wait**, biometric; then 7 days or indefinitely; still an
  "Install anyway" warning). **ADB installs are exempt.** "If the advanced flow is disabled updates to unregistered
  apps will fail" (FAQ, 2026-03-25). That covers our in-app updater.
- No Google page says registration lowers or removes Play Protect warnings. They are separate systems.

### 1.6 Reputation (install count)
- ~31,900 asset downloads across all releases (GitHub API, includes updater fetches); v2.5.1 5,839.
- Google says "Play Protect is deliberately cautious about apps it has rarely seen" only via third parties; Google's
  own pages tie the *unknown-app* prompts to newness, not the *harmful* verdict.

## 2. Would rotating the key (v3 lineage) fix it?

**Not the Play Protect verdict (no evidence).** It fixes the debug name **in the v3 block only**, and gives a clean
key to register. Do it as a planned 2.6 change.

### 2.1 Exact steps (📐 from `apksigner 36.0.0 --help` and the [apksigner page](https://developer.android.com/tools/apksigner); not run)
1. Make the new key (owner's Mac; strong password into Keychain like the current one; RSA 4096 or EC P-256;
   proper subject, e.g. `CN=CallVault, O=<owner's choice>`). Back up key + password off the Mac before step 2.
2. Make the lineage (old vouches for new), explicitly no rollback for the old key:
   ```
   apksigner rotate --out signing/callvault.lineage \
     --old-signer --ks signing/callvault-signing.keystore --ks-key-alias androiddebugkey \
       --set-installed-data true --set-shared-uid true --set-permission true --set-rollback false --set-auth true \
     --new-signer --ks signing/callvault-release-2026.keystore
   ```
   (Capability flags are set on the **old** signer: they say what the old cert may still do.)
3. Sign every release from then on with **both** keys + the lineage, rotation applied from API 28:
   ```
   apksigner sign --ks signing/callvault-signing.keystore --ks-key-alias androiddebugkey \
     --next-signer --ks signing/callvault-release-2026.keystore \
     --lineage signing/callvault.lineage --rotation-min-sdk-version 28 \
     --v1-signing-enabled true --v2-signing-enabled true --out CallVault.apk app-release-unsigned.apk
   ```
   - `--rotation-min-sdk-version 28` (or 30, our minSdk): **without it**, Android 11–12L users keep seeing the old
     signer, because the default targets v3.1 = Android 13+ ([v3.1 spec](https://source.android.com/docs/security/features/apksigning/v3-1)).
     The apksigner page warns: once a rotated key has shipped to 12L-or-lower devices with 28, keep using 28.
   - `--min-sdk-version` defaults to the manifest's 30; no need to pass it.
   - Passwords via `--ks-pass env:…` / Keychain, never `pass:` on the command line.
4. AGP's `signingConfig` has no lineage option, so this is a post-build `apksigner` step (a script that
   `assembleRelease` runs unsigned, then signs). Debug CallVault builds (signed with the CallVault key since
   2026-12-08) must use the same script, or they can't install over a rotated install.
5. Check every rotated APK: `apksigner verify --print-certs -v CallVault.apk` (v3 signer = new cert, "Number of
   signers"/lineage shown) and `apksigner lineage --in CallVault.apk --print-certs` (both certs, old cert's
   capabilities: rollback false).

### 2.2 What it does **not** change
- apksigner help for `--lineage`: "if v1 or v2 signing is enabled, the first (oldest) entry in the lineage must have
  a signer provided, so that it can be used for those v1 and/or v2 signing." So our v1 (JAR) and v2 blocks stay
  signed by **CN=Android Debug** for as long as we ship v1/v2 (#90: v1 is there for SAI and similar installers).
  Android 11+ uses the v3 block, so the platform sees the new key; SAI, 4pda's checkers and anything that reads
  META-INF will still show the debug name. Dropping v1/v2 would undo #90. **Open decision**: test what SAI does with
  a v2+v3-only APK, and what Play Protect reads. No answer found online.
- The new key starts with **zero install history** for Play Protect and for registration eligibility (§3).

### 2.3 Existing users updating
- **Android accepts it**: minSdk 30 ≥ 28, the old cert is in the lineage with installed-data capability, so the
  update installs over and keeps data. UID is unchanged.
- **Our in-app updater refuses it** today: `ApkVerifier.kt` requires exactly one signer whose SHA-256 equals
  `c875ffd0…`. On a rotated APK `apkContentsSigners` is the **new** cert (we infer from the API; to confirm on the
  emulator), so the check fails. Hence a two-step release:
  1. Release **N** (still old-key only): `ApkVerifier` accepts either the old cert alone, **or** the new cert when
     `signingInfo.signingCertificateHistory` starts with the old cert. Pin both SHA-256s.
  2. Release **N+1**: first rotated release.
  Users who skip N must install N+1 by hand from GitHub (Android accepts it; only our updater refuses). Leave
  weeks between N and N+1.
- Shell-install path (`pm install` from the recorder) goes through `ApkVerifier` too, so the same rule covers it.

### 2.4 What else the key touches
| Thing | Affected? | Why |
|---|---|---|
| ADB pairing | **No** | Our ADB identity is a separate RSA key the app generates and keeps in its private files (`AdbConnectionManager.kt`: `adbkey`, `adbkey.pem`). Not the APK key. Data survives a lineage update. |
| Shizuku | **No** (📐 from source) | Shizuku stores granted apps by **UID** + package (`ShizukuConfigManager.java`), no signature check; UID stays. |
| `WRITE_SECURE_SETTINGS` grant | Same as any update | Existing rule `reinstall-drops-write-secure-settings` still applies; rotation adds nothing. |
| Private backup repo / signing backups | **Yes** | Back up the new keystore **and** `callvault.lineage` (encrypted, `~/Archive/callvault/signing-backup/` + off-Mac). Pre-releases on madkongo/callvault-private-backup must be lineage-signed after N+1. |
| Rollback ("Tier 2" downgrade) build | **Yes** | It is 2.5.1 code, so its `ApkVerifier` pins the old cert only. After rotation: (a) it must be **re-signed with the lineage**, because an old-key-only APK cannot install over a rotated install when rollback=false; (b) its updater would refuse later rotated releases unless its verifier is patched too. Any prepared rollback APK built before rotation is unusable afterwards. |
| BabApps reporter/test builds | **Yes** | Same signing script, or they fail with INSTALL_FAILED_UPDATE_INCOMPATIBLE on rotated phones. |
| Android 11 (API 30) rollback quirk | Note | Before Android 12 the platform could not roll back a just-rotated APK unless the old key had the rollback capability (v3.1 spec). We never roll back via the platform; only matters for `pm rollback-app`. |
| Old key | Keep forever | Needed for v1/v2 blocks and every future lineage extension. |

## 3. Registering the package and key under the owner's verified account

The owner's Play Console account (MadKongo) is identity-verified (memory `android-developer-verification`, checked
2026-11-05), so he uses **Play Console → Android developer verification**, not a new Android Developer Console
account ([Play Console guide](https://developer.android.com/developer-verification/guides/google-play-console);
[steps](https://support.google.com/googleplay/android-developer/answer/16761053)).

Steps for an **existing** package (has installs):
1. Android developer verification → **Package names** → **Register package name** → `com.baba.callvault` + friendly name.
2. Pick a key from the **eligible** list, or **Other keys** + a request with a rationale (may be refused).
   Eligibility: a key with >50% of known installs registers directly; otherwise keys with ≥50 installs; otherwise
   first come, first served ([ADC guide](https://developer.android.com/developer-verification/guides/android-developer-console)).
   **c875ffd0 is the key with our installs**, so it should be the eligible one. A brand-new rotated key has
   no installs and would need the request route. **So register with the old key first, then add the new key.**
3. Prove ownership: **Upload APK** → copy the snippet → put it in `app/src/main/assets/adi-registration.properties`
   → build a release APK signed with that key → upload. Google checks the signature.
4. Add more keys by repeating the upload ("Adding additional keys"); multiple keys per package are allowed (FAQ,
   2026-03-23).

What is unknown:
- **Whether the console accepts a `CN=Android Debug` certificate.** No Google page says. If it refuses, that is the
  real reason to rotate first, then use "Other keys" with the new key (rationale: rotated from the majority key,
  lineage in the APK).
- Whether the install-time check reads the v3 signer (new key) or the lineage. Register **both** keys, so it does
  not matter.

Does registration stop the Play Protect warning? **No source says so.** It stops the 2027 *verification* block,
which is a different dialog. Treat them separately.

**Play Protect appeal** ([form](https://support.google.com/googleplay/android-developer/contact/protectappeals), from the
[dev guidance](https://developers.google.com/android/play-protect/warning-dev-guidance)):
- For **"Harmful app blocked"** (PHA) only. Google: appeals are not relevant to "Send app for security check" and
  won't remove it. Apps removed from Play use a different form.
- Before appealing, confirm the app meets the Mobile Unwanted Software principles and is not a PHA. One appeal
  per enforcement action. The page does not list required materials. Prepare: package, version, SHA-256 of the
  APK, cert SHA-256, GitHub release URL, source URL, what the shell daemon does and how the user consents.
- Free My TV (§1.4) is filing one now; no outcome yet. Worth watching.

## 4. Recommendation

**Order:**
1. **Before 2.5.2 is published (Claude, now):** install `release/2.5.2` the way users do (download in Chrome,
   tap the file) on a Google-certified emulator image with Play Protect on, and on the OP9. Record the exact
   dialog text. If "App blocked to protect your device" appears, the notification listener (item 113) needs a
   decision before shipping. (Emulator through `heavy-job`, headless.)
2. **Capture evidence next time**: ask reporters for the full dialog text and "More details" screenshot. Add the
   seven-dialog table above to SUPPORT.md. Without the text we cannot tell a verdict from an unknown-app prompt.
3. **Owner, his account:** file a Play Protect appeal **only once a "Harmful app blocked" dialog is captured** on a
   published release. It is his developer form; we never file it.
4. **Owner, his account (before January 2027):** register `com.baba.callvault` with c875ffd0. We prepare the APK
   with his snippet; he does the console steps and the upload. If the console refuses the debug cert, go to step 6
   first.
5. **Updater test (Claude):** consider an experiment build without `REQUEST_INSTALL_PACKAGES` behaviour visible
   (e.g. check-only updater) on the emulator, to see if the verdict follows it. Only an experiment; the updater
   is a core feature and any change needs its own design (owner rule: no lesser-evil trade).
6. **2.6, key rotation (planned change):**
   - N: ship `ApkVerifier` that accepts old **or** new-with-old-in-history. Old key only.
   - Owner makes the new key (his Mac, his Keychain, his off-Mac backup). Claude writes the signing script.
   - N+1: first rotated release. Owner adds the new key in the console (upload an APK with the new snippet).
   - Rotate the Tier 2 rollback build and every test-build path at the same time.
   - Update 4pda header text (the v3 signer is new; v1/v2 still show the old name unless #90 is revisited).

**Owner's own actions (we never do these):** making and backing up the new key off the Mac; any Play Console
step (register package, add keys, upload proof APKs); the Play Protect appeal; changing the 4pda header.

**Risks:**
- Losing the new key **or** the lineage file after N+1 = no more updates (same as today's key).
- Users who skip N cannot self-update to N+1 (manual GitHub install works).
- A pre-rotation APK (old test builds, an old rollback APK) can no longer install over rotated phones.
- Rotation may not change Play Protect at all; the new key might even look *less* known at first (inferred).
- Android 17 brings v3.2 hybrid (post-quantum) signing, which needs **two new keys** that are not in the history
  (see New finds). If we want v3.2 soon, plan it with this rotation so we rotate once, not twice.

**Test plan (emulator first, then OP9; never the OP12):**
1. Install current release (old key) on cv-a11, cv-a13, cv-a17 AVDs (`heavy-job`, `-no-window`). Pair, record a test, add a star/note.
2. Build N+1 with throwaway keys (a scratch copy of the APK and **throwaway** old/new keys, never the real keystore)
   to prove the procedure: `apksigner rotate`, `sign --lineage --rotation-min-sdk-version 28`.
3. `apksigner verify --print-certs -v` → v3 signer = new; v1/v2 signer = old; `apksigner lineage --print-certs`
   → old has installed-data true, rollback false.
4. `adb install -r` over the old-key install on each AVD: success; data, pairing, Shizuku grant intact;
   `dumpsys package com.baba.callvault | grep -A3 signatures` shows the new cert / past signatures.
5. Same through the in-app updater: version N (new verifier) → N+1 succeeds; version N-1 (old verifier) → refused
   with "does NOT match the pinned release cert" in the log (expected).
6. Try installing an old-key-only APK with a higher code over N+1 → expect `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.
7. Only after all pass on throwaway keys: the owner makes the real key, and the run repeats with real keys on the OP9.

## New finds

- **Android 17 APK Signature Scheme v3.2 (hybrid post-quantum)**: one classical + one ML-DSA-65/87 signer; AOSP
  requires both keys to be new (not in history), treated as a rotation. A team ran it end to end with build-tools
  37.0.0 on 2026-12-08 ([AstryxBook #263](https://github.com/ofirc73/AstryxBook/issues/263)). We have build-tools
  36.0.0 only. Relevant to *when* we rotate.
- **`apksigner lineage`** subcommand: prints and edits capabilities in a lineage or an APK (`--print-certs`), e.g. to
  revoke the old key's rights later.
- **Enhanced fraud protection vs our 2.5.2 notification listener** (§1.2), not on any of our lists before.
- **A wave of "Harmful app blocked" on GitHub-distributed apps in Oct–Dec 2026** (§1.4), several on Pixels with
  Android 17 like our reporter. Most common shared trait: a self-updater.
- **Registration APIs**: Android Developer ID Status API (check package eligibility/status) and Console API (register
  packages and keys from CI) ([ADC guide](https://developer.android.com/developer-verification/guides/android-developer-console)).
  The Status API could let us check `com.baba.callvault`'s eligible key without the owner opening the console.
- **Android Studio Panda 4+** shows registration status when building a signed APK (FAQ).
- **Limited distribution account** is now 50 devices (FAQ, 2026-11-30); our backlog note says 20 — outdated.
- **Sanctioned countries**: verification checks do not run on devices physically there (FAQ, 2026-09-30).

Covered: Google dev guidance + PHA categories + appeals form; developer-verification guides, FAQ, Play Console
and ADC guides; AOSP v3 and v3.1 specs; apksigner page + local `--help`; Google security blog 2026-02-19; Android
Authority / Help Net Security (2026-11-19/20); GitHub issue search ("Play Protect harmful", key rotation lineage,
rotation-min-sdk-version); Syncthing forum. App-store research (the usual first step) does not apply: this is a
platform-policy question, not a market one.
