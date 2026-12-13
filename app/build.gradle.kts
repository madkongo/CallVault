import java.time.Duration
/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.ksp)
}

val scrcpyVersion = "4.0"
val scrcpyServerUrl = "https://github.com/Genymobile/scrcpy/releases/download/v$scrcpyVersion/scrcpy-server-v$scrcpyVersion"
val scrcpyServerSha256 = "84924bd564a1eb6089c872c7521f968058977f91f5ff02514a8c74aff3210f3a"
val scrcpyServerAssetName = "scrcpy-server"
val scrcpyDownloadDir = layout.buildDirectory.dir("generated/scrcpy/assets")
val scrcpyServerAssetFile = scrcpyDownloadDir.map { it.file(scrcpyServerAssetName) }
val libphonenumberMetadataDir = layout.buildDirectory.dir("generated/libphonenumber/assets")

// Detect if we're running in a CI environment (e.g., GitHub Actions).
val isEnvironmentGithubCI = providers.environmentVariable("GITHUB_ACTIONS").isPresent

// True only when a release-producing task is in the requested task graph (assembleRelease,
// bundleRelease, packageRelease, lintVitalRelease, …). The release keystore is required ONLY for
// real release builds — so debug-only CI jobs (notably CodeQL's `compileDebugSources`) don't trip
// the keystore check at configuration time, while `assembleRelease` still fails loudly on a missing
// secret. `taskNames` reflects what was requested on the command line (":app:assembleRelease", etc.).
val isReleaseBuildRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }

abstract class DownloadAssetTask : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:Input
    abstract val assetName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun download() {
        val targetFile = outputDir.get().file(assetName.get()).asFile

        // Internal check to skip if already correct
        if (targetFile.exists() && calculateSha256(targetFile).equals(sha256.get(), ignoreCase = true)) {
            println("${assetName.get()} is already up-to-date.")
            return
        }

        targetFile.parentFile.mkdirs()
        println("Downloading ${assetName.get()}...")

        URI(url.get()).toURL().openStream().use { input ->
            targetFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        val actualHash = calculateSha256(targetFile)
        if (!actualHash.equals(sha256.get(), ignoreCase = true)) {
            targetFile.delete()
            throw GradleException("SHA256 mismatch! Expected ${sha256.get()} but got $actualHash")
        }
    }

    private fun calculateSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var bytesRead = input.read(buffer)
            while (bytesRead != -1) {
                digest.update(buffer, 0, bytesRead)
                bytesRead = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
abstract class ExtractMetadataTask : Sync() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty
}

val downloadScrcpyServer = tasks.register<DownloadAssetTask>("downloadScrcpyServer") {
    url.set(scrcpyServerUrl)
    sha256.set(scrcpyServerSha256)
    assetName.set(scrcpyServerAssetName)
    outputDir.set(scrcpyDownloadDir)
}

val extractLibphonenumberMetadata = tasks.register<ExtractMetadataTask>("extractLibphonenumberMetadata") {
    val lib = libs.libphonenumber.get()
    val jarFile = project.configurations
        .detachedConfiguration(project.dependencies.create(lib))
        .singleFile

    from(zipTree(jarFile)) {
        include("com/google/i18n/phonenumbers/data/**")
        eachFile {
            relativePath = RelativePath(true, "phonenumber_data", name)
        }
        includeEmptyDirs = false
    }
    outputDir.set(libphonenumberMetadataDir)
    into(outputDir)
}

// In-repo source of truth for the app version. Releases are built LOCALLY from these defaults (the
// signing key that existing installs can update over lives on the maintainer's machine, not in CI),
// so `./gradlew :app:assembleRelease` with no -P flags must produce exactly the shipped artifact.
//
// BUMP BOTH every release: versionName to match the CHANGELOG, and versionCode strictly upwards.
// Android refuses to install a lower versionCode over a higher one, and uninstalling to get around
// that would destroy the device's ADB pairing — so a versionCode that goes backwards is not a
// cosmetic mistake, it strands that device on the old build.
// A -PversionCode that is not a positive integer stops the build: `-PversionCode=2O680` (letter O) used to parse as null
// and silently build the default 20610 (N2-120).
val ciVersionCode = providers.gradleProperty("versionCode").map { raw ->
    raw.toIntOrNull()?.takeIf { it > 0 }
        ?: throw GradleException("-PversionCode must be a positive integer, got '$raw'")
}.orElse(20961)

val ciVersionName = providers.gradleProperty("versionName").orElse("2.5.2.1")

// Any release build needs a versionCode that no OTHER build has used (tools/ci/versioncode-highest-issued.txt, "<code> <versionName>" of
// the highest code ever built, from the BabApps build ledger): above it, or equal to it with the very same versionName (a real
// rebuild of that release candidate). An equal code with another name would put two different APKs on one code. The release bump
// raises only the default code above; both tools/ci/ files are raised after publishing (docs/dev-notes/release-version-codes.md).
val highestIssued: Pair<Int, String>? = rootProject.file("tools/ci/versioncode-highest-issued.txt")
    .takeIf { it.isFile }?.readText()?.trim()?.split(Regex("\\s+"), limit = 2)
    ?.let { parts -> parts[0].toIntOrNull()?.let { it to parts.getOrElse(1) { "" } } }
val releaseArtifactTask = Regex("""(?i)(^|:)(assemble|bundle|package)\w*release\w*$""")
if (gradle.startParameter.taskNames.any { releaseArtifactTask.containsMatchIn(it) } && highestIssued != null) {
    val (issuedCode, issuedName) = highestIssued
    val code = ciVersionCode.get()
    val name = ciVersionName.get()
    if (code < issuedCode || (code == issuedCode && name != issuedName)) {
        throw GradleException(
            "A release build needs a versionCode above the highest ever built ($issuedCode $issuedName, tools/ci/versioncode-highest-issued.txt), " +
                "or that same code with the same versionName; got $code $name. Bump the default or pass -PversionCode."
        )
    }
}
val ciBuildNumber = providers.gradleProperty("ciBuildNumber").orElse("Local")

// The ABI set every shipped build carries. AgentAbiDefaultTest pins this through BuildConfig.NATIVE_ABIS.
val defaultNativeAbis = listOf("arm64-v8a")

// -PagentAbi=<abi>[,<abi>] is for AGENT TEST BUILDS ONLY: it limits the ndk abiFilters (and with them
// the whisper.cpp / llama.cpp CMake builds) to the listed ABIs, e.g. arm64-v8a for a phone, plus x86_64
// when the emulator is used. With no property the build is exactly the default above. A release, or
// any build that goes to a reporter, must never use it: a release-producing task refuses it unless
// -PagentAbiAllowRelease=true is also given (needed for release-signed OP9 test builds), and the
// versionName gets an "-abi" suffix whenever it is on.
val agentAbiRequested: List<String>? = providers.gradleProperty("agentAbi").orNull
    ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
val supportedAgentAbis = setOf("arm64-v8a", "x86_64")
if (agentAbiRequested != null) {
    if (agentAbiRequested.isEmpty() || !supportedAgentAbis.containsAll(agentAbiRequested)) {
        throw GradleException("-PagentAbi must list one or more of $supportedAgentAbis, got $agentAbiRequested")
    }
    if (isReleaseBuildRequested && providers.gradleProperty("agentAbiAllowRelease").orNull != "true") {
        throw GradleException(
            "-PagentAbi is for agent test builds only and is refused with a release (release-signed) build. " +
                "Add -PagentAbiAllowRelease=true only for a release-signed phone test build that will not be published."
        )
    }
}
val nativeAbis: List<String> = agentAbiRequested?.distinct() ?: defaultNativeAbis

// -PagentNativeNoDebugInfo=true compiles the native code with -g0. Measured on a debug build, debug info
// was ~90% of the native build output (app/.cxx 635 MB -> 45 MB). Same rules as -PagentAbi: refused with
// a release build unless -PagentAbiAllowRelease=true, and named in the versionName ("-nodbg").
// (A single ggml CPU variant was measured too: the seven variants are only ~90 MB of .cxx, so it is not
// worth changing which kernels run in a test build.)
val agentNoDebugInfo = providers.gradleProperty("agentNativeNoDebugInfo").orNull == "true"
if (agentNoDebugInfo && isReleaseBuildRequested &&
    providers.gradleProperty("agentAbiAllowRelease").orNull != "true"
) {
    throw GradleException(
        "-PagentNativeNoDebugInfo is for agent test builds only and is refused with a release " +
            "(release-signed) build. Add -PagentAbiAllowRelease=true only for a release-signed phone " +
            "test build that will not be published."
    )
}
val agentSuffix = (if (agentAbiRequested != null) "-abi" else "") +
    (if (agentNoDebugInfo) "-nodbg" else "")
val agentFlagsActive = agentSuffix.isNotEmpty()

// -PisolateTestApp builds the debug variant under its own applicationId so instrumented tests can be
// run on a device that is already carrying a working release build. Off by default: it must not
// change the ordinary `installDebug` loop, which deliberately reinstalls over the top.
val isolateTestApp = providers.gradleProperty("isolateTestApp").isPresent

// Resolves mockk's dependency tree so the test JVMs can load its ByteBuddy agent statically (see the test fork settings).
val mockkAgent by configurations.creating

android {
    namespace = "com.baba.callvault"
    compileSdk = 36

    // Required for libaudiohandoff.so, the native half of "Resilient recording".
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.baba.callvault"
        minSdk = 30
        targetSdk = 36
        versionCode = ciVersionCode.get()
        versionName = ciVersionName.get() + agentSuffix

        // arm64 only. Every device this app can run on (minSdk 30, and the ADB-over-binder daemon it
        // depends on) is arm64, and shipping one ABI keeps the APK small. Only -PagentAbi changes it
        // (see defaultNativeAbis above).
        ndk { abiFilters += nativeAbis }
        buildConfigField("String", "NATIVE_ABIS", "\"${nativeAbis.joinToString(",")}\"")
        buildConfigField("boolean", "AGENT_ABI_ACTIVE", agentFlagsActive.toString())
        // The exact versionName suffix of an agent build ("", "-abi", "-nodbg" or "-abi-nodbg").
        buildConfigField("String", "AGENT_SUFFIX", "\"$agentSuffix\"")

        // Instrumented tests. Added with on-device transcription: the JNI bridge to whisper.cpp
        // cannot be verified by a JVM unit test, and a wrong language parameter or a mismatched
        // native symbol fails only at runtime — silently producing confident nonsense rather than
        // crashing. See app/src/androidTest.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Default provider authority. Only an isolated instrumented build overrides it; every normal
        // build resolves to exactly the string RecorderBinderProvider.AUTHORITY hardcodes, so release
        // output is unchanged.
        manifestPlaceholders["recorderAuthority"] = "com.baba.callvault.recorder"

        // 16 KB page sizes (Android 15+ devices that run with 16 KB pages). NDK 27 still links with
        // 4 KB LOAD-segment alignment by default, and a 4 KB-aligned .so fails to load on such a phone.
        // This flag makes the NDK toolchain add -Wl,-z,max-page-size=16384 to every library we build
        // (whisper, llama, ggml and its CPU variants, audiohandoff). NDK 28+ does this by default.
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                // Agent-only (see agentNoDebugInfo above); absent in every default build.
                if (agentNoDebugInfo) arguments += "-DCALLVAULT_AGENT_NO_DEBUG_INFO=ON"
            }
        }

        buildConfigField("String", "CI_BUILD_NUMBER", "\"${ciBuildNumber.get()}\"")

        buildConfigField("String", "SCRCPY_VERSION", "\"$scrcpyVersion\"")
        buildConfigField("String", "SCRCPY_SERVER_SHA256", "\"$scrcpyServerSha256\"")
        buildConfigField("String", "SCRCPY_SERVER_ASSET_NAME", "\"$scrcpyServerAssetName\"")
    }
    // Local release keystore (gitignored). This is the SAME key the published debug builds used
    // (cert c875ffd0…), preserved here so `assembleRelease` produces a NON-debuggable APK that
    // existing installs can still update over in place. Guard/back this file up — losing it means
    // no more in-place updates for existing users, ever.
    // The file is found in this checkout, else at the path in the Gradle property callvaultSigningKeystore (set in
    // ~/.gradle/gradle.properties, so worktrees find the one key). Its password is never in the repo: the env
    // CALLVAULT_SIGNING_PASSWORD, else the macOS Keychain item "callvault-signing" (account "callvault").
    // Security review 2026-12-08 (BabApps #546): the key had the default "android" password and was also the Mac's
    // shared debug key; it is now separate and every CallVault build (debug and release) signs with it.
    val localReleaseKeystore = rootProject.file("signing/callvault-signing.keystore").takeIf { it.exists() }
        ?: (project.findProperty("callvaultSigningKeystore") as String?)?.let { file(it) }?.takeIf { it.exists() }
        ?: rootProject.file("signing/callvault-signing.keystore")
    val localSigningPassword: String? = System.getenv("CALLVAULT_SIGNING_PASSWORD")?.takeIf { it.isNotEmpty() }
        ?: runCatching {
            providers.exec {
                commandLine("security", "find-generic-password", "-s", "callvault-signing", "-a", "callvault", "-w")
                isIgnoreExitValue = true
            }.standardOutput.asText.get().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    val localSigningReady = localReleaseKeystore.exists() && localSigningPassword != null

    signingConfigs {
        // Signing config for CI environments. Only demand the keystore env when a release build is
        // actually requested — otherwise a debug-only CI job (e.g. CodeQL's `compileDebugSources`)
        // would fail here at configuration time even though it never signs a release APK.
        create("ci-release") {
            if (isEnvironmentGithubCI && isReleaseBuildRequested) {
                storeFile = file(System.getenv("KEYSTORE_FILE") ?: throw GradleException("Keystore file not provided for release signing. env variable: KEYSTORE_FILE"))
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: throw GradleException("Keystore password not provided for release signing. env variable: KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: throw GradleException("Key alias not provided for release signing. env variable: KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD") ?:throw GradleException("Key password not provided for release signing. env variable: KEY_PASSWORD")
                // Sign with v1 (JAR) as well as v2. minSdk 30 lets AGP drop v1 by default, which
                // produces a v2-only APK: any re-processing in transit (a messenger, a file manager)
                // strips the whole-file v2 block with no fallback, and some third-party installers look
                // only for the v1 certificate in META-INF and refuse the file as "no certificates"
                // (a tester, 2026-11-08). v1+v2 is the install-everywhere pair; the cert is unchanged,
                // so updates over every prior (v2-only) release still work.
                enableV1Signing = true
                enableV2Signing = true
            }
        }
        // Local release signing (maintainer machine). Same key/creds as the app's historical debug
        // keystore (default alias/password), so the cert matches every prior release.
        create("local-release") {
            if (localSigningReady) {
                storeFile = localReleaseKeystore
                storePassword = localSigningPassword
                keyAlias = "androiddebugkey"
                keyPassword = localSigningPassword
                // v1 (JAR) + v2, so the APK installs on file managers/installers that look for the
                // old-style certificate and survives re-processing in transit. See the CI config above.
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }
    buildTypes {
        release {
            // R8/minification is DISABLED: the privileged recorder daemon is launched out-of-process
            // by `app_process` via a string classpath reference (com.baba.callvault.server.RecorderServer),
            // so R8 can't see it as reachable and strips its internals — breaking recording. This matches
            // the (un-minified) v1.1.x releases. Re-enabling minify would require comprehensive -keep rules
            // for the whole daemon class graph plus on-device verification.
            isMinifyEnabled = false
            isShrinkResources = false
            // #393 enable gate (D3-6): the Wi-Fi-call far-side switch is ON. The owner decided 2026-12-04 that it ships ON in the
            // 2.5.2 Telegram build. -PwifiCallSwitch=false still builds it OFF (then 2.5.1's Samsung route is used exactly as
            // before). See CallSwitchEnable.
            buildConfigField("boolean", "WIFI_CALL_SWITCH", (project.findProperty("wifiCallSwitch") != "false").toString())
            // Call watch kill switch (design 2026-12-10 §5.17, D8): OFF in release until the owner's phone test passes; -PcallWatch=true builds it in
            // (the beta setting, itself OFF by default, then decides).
            buildConfigField("boolean", "CALL_WATCH", (project.findProperty("callWatch") != "false").toString())
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // release build type defaults to debuggable=false — the whole point of shipping this
            // instead of assembleDebug. Sign with the CI key on CI, else the local release keystore.
            when {
                isEnvironmentGithubCI -> {
                    println("Configuring release build for CI environment. Official release signing keys will be used.")
                    signingConfig = signingConfigs.getByName("ci-release")
                }
                localSigningReady -> {
                    signingConfig = signingConfigs.getByName("local-release")
                }
                else -> println("No release keystore or its password (Keychain item callvault-signing); release APK will be unsigned.")
            }
        }

        // Opt-in isolation for instrumented runs: -PisolateTestApp
        //
        // The only test device is the maintainer's daily driver, running a release build that is
        // actively recording calls. Installing a debug APK over it replaces a working recorder and
        // drops WRITE_SECURE_SETTINGS, forcing a re-grant before recording works again.
        //
        //   ./gradlew connectedDebugAndroidTest -PisolateTestApp
        //
        // installs under its own applicationId instead, alongside the real app, and leaves it alone.
        // This is a property rather than a separate build type on purpose: AGP creates unit-test
        // tasks only for `testBuildType`, so introducing one and pointing testBuildType at it
        // silently deletes `testDebugUnitTest` — the command this project and its docs use
        // everywhere. Plain `installDebug` is likewise unaffected, so the normal
        // reinstall-over-the-top dev loop still works.
        debug {
            // #393 enable gate: ON, as in release (owner decision 2026-12-04, ships ON in the 2.5.2 Telegram build);
            // -PwifiCallSwitch=false builds it OFF.
            buildConfigField("boolean", "WIFI_CALL_SWITCH", (project.findProperty("wifiCallSwitch") != "false").toString())
            // Call watch (design 2026-12-10 §5.17): built in for debug/test builds; the beta setting (OFF by default) decides. -PcallWatch=false builds it out.
            buildConfigField("boolean", "CALL_WATCH", (project.findProperty("callWatch") != "false").toString())
            // Debug builds keep the app's own certificate (installs over every existing CallVault stay possible). Without the
            // key or its password they fall back to the Mac's debug key, a DIFFERENT certificate: such an APK can never be
            // installed over CallVault (install-over fails, and uninstalling is never allowed), so say so loudly.
            if (localSigningReady) signingConfig = signingConfigs.getByName("local-release")
            else println("WARNING: CallVault signing key or its password not found; this debug APK will NOT install over an existing CallVault.")
            if (isolateTestApp) {
                applicationIdSuffix = ".instrtest"
                // Two installs cannot share a ContentProvider authority. Only the isolated build
                // moves; every normal build keeps the authority RecorderBinderProvider.AUTHORITY
                // expects. The isolated build never uses that provider — the instrumented tests
                // exercise the whisper.cpp JNI bridge, which needs no provider and no daemon.
                manifestPlaceholders["recorderAuthority"] = "com.baba.callvault.instrtest.recorder"
            }
        }
    }
    compileOptions {
        sourceCompatibility =  JavaVersion.VERSION_17
        targetCompatibility =  JavaVersion.VERSION_17
    }
    // Builds libaudiohandoff.so (see src/main/cpp).
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        // Required: the app and the shell-uid app_process daemon talk over the generated AIDL stubs
        // (IRecorderService, BinderContainer).
        aidl = true
        buildConfig = true
    }
    packaging {
        // Exclude the original metadata from libphonenumber to avoid conflicts with our extracted version. This ensures only our processed assets are included in the final APK.
        resources.excludes.add("com/google/i18n/phonenumbers/data/**")
        // REQUIRED, do not remove: extracts native libs to nativeLibraryDir on install. The shell-uid
        // app_process DAEMON has no app classloader library-search path, so it can only load
        // libaudiohandoff.so from an explicit on-disk path (<apkDir>/lib/arm64/). Left uncompressed
        // inside the APK it would not exist as a file for the daemon to load.
        jniLibs {
            useLegacyPackaging = true
            // F-Droid reproducible builds: Gradle's own strip step (llvm-strip at packaging time) is a
            // known source of intermittent non-reproducible .so files, so it is turned off. Our CMake
            // libraries are stripped at LINK time instead (see src/main/cpp/CMakeLists.txt), which is
            // deterministic and keeps the APK the same size. The prebuilt .so files from AARs
            // (Conscrypt, androidx.graphics, spake2) already ship stripped.
            keepDebugSymbols += "**/*.so"
        }
    }
    androidResources {
        generateLocaleConfig = true
    }
    // F-Droid's scanner rejects the Play dependency-metadata block AGP adds to the APK/AAB signing
    // block by default. Build metadata only; no code or signing change (N43).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            // Some tests read source files (ModeAwareUiTest scans the UI for a cached privileged mode).
            // Declared as inputs so a source-only change re-runs them instead of being "up to date".
            all {
                // Owner-approved 2026-11-26: parallel test JVMs, and; 2026-11-30 (owner OK) three instead of four: four at 1.5 GB each
                // pushed the 16 GB Mac deep into swap when two runs overlapped. Override with -PcvTestForks=N.
                //
                // a hard cap so that a hung test fails in minutes instead of holding the shared build lock for 30.
                it.maxParallelForks = (project.findProperty("cvTestForks") as String?)?.toInt() ?: 3
                // A fresh test JVM after every 150 test classes (BabApps #470): a static, WorkManager or Room row one class leaves
                // behind can reach at most the later classes of the same batch, never the rest of the run. The isolation rules and
                // TestIsolationGuardTest prevent the known leaks; this bounds the unknown ones. 0 turns it off.
                it.forkEvery = (project.findProperty("cvTestForkEvery") as String?)?.toLong() ?: 150L
                // GitHub's runners take well over 15 minutes for the ~15,000 tests (CI run 48779942502 timed out with no failure),
                // so CI gets 45; on the shared Mac a hung test must still fail fast.
                // -PcvTestTimeoutMin=N lets the merge gate (callvault-gate-and-merge gate.sh) allow more time when other sessions load
                // the shared Mac (2026-12-13: every gate cut off at 15 min with 0 failures). Plain local runs keep 15 to fail a hang fast.
                it.timeout.set(Duration.ofMinutes((project.findProperty("cvTestTimeoutMin") as String?)?.toLong()
                    ?: if (isEnvironmentGithubCI) 45L else 15L))
                it.inputs.dir("src/main/java/com/baba/callvault/ui")
                // The guard tests scan the whole main source tree, the notice and licence files and the lint exceptions
                // (BabApps #402): a change to any of them must re-run the tests instead of being skipped as up to date.
                it.inputs.dir("src/main/java").withPropertyName("guardMainSources")
                it.inputs.file("../NOTICE.md").withPropertyName("guardNotice")
                it.inputs.file("lint.xml").withPropertyName("guardLintConfig")
                it.inputs.dir("../aboutLibrariesConfig/libraries").withPropertyName("guardLicenceJson")
                it.inputs.dir("src/test/resources/guards").withPropertyName("guardBaselines")
                // conscrypt-android on the test classpath has no Linux host library, so Robolectric's default
                // Conscrypt install failed 472 tests on GitHub's ubuntu runners (found by the frce552-collab fork,
                // 2026-11-08). macOS passes either way. No test needs Conscrypt.
                it.systemProperty("robolectric.conscryptMode", "OFF")
                // See UserSidecarBackfill.scheduleNow: no stray background drain between tests that share a JVM.
                it.systemProperty("cv.noBackfillNow", "true")
                // A test JVM that runs out of heap must die at once with a dump, not spin at 100% CPU in the garbage collector until the
                // timeout (BabApps #431 round 4). Whether heap exhaustion caused the earlier hangs is UNPROVEN; this makes the next one show.
                it.maxHeapSize = "1536m"
                it.doFirst { layout.buildDirectory.dir("test-heapdumps").get().asFile.mkdirs() } // the JVM does not create the dump directory
                // mockk's inline mocking self-attaches the ByteBuddy agent at the first mock: it spawns an external process and a
                // temp attach file, which failed under load ("Could not self-attach to current VM using external process", dozens of
                // tests, passes on re-run). Loading the agent statically at fork start removes the attach step (it is also what JDK 21+
                // wants). The jar comes from mockk's own resolved dependencies, so it is always the version mockk was built against.
                val testTask = it
                val agentFiles = mockkAgent
                it.doFirst {
                    val agentJar = agentFiles.files.single { f -> f.name.startsWith("byte-buddy-agent-") }
                    testTask.jvmArgs("-javaagent:${agentJar.absolutePath}")
                }
                it.jvmArgs(
                    "-XX:+HeapDumpOnOutOfMemoryError",
                    "-XX:HeapDumpPath=${layout.buildDirectory.get().asFile}/test-heapdumps",
                    "-XX:+ExitOnOutOfMemoryError",
                )
            }
        }
    }
    lint {
        // Fail the build if any shipped locale is missing a translatable string, or has a
        // stale key that no longer exists in the default resources. This prevents the
        // "first page stays English" class of regressions where new strings ship untranslated.
        warningsAsErrors = false
        error += setOf("MissingTranslation", "ExtraTranslation")
        // Lint is a gate (BabApps #444): abortOnError stays at its default, and every exception is a reasoned,
        // path-scoped <ignore> in lint.xml (no lint-baseline.xml, which would drop the reasons).
        lintConfig = file("lint.xml")
    }
}

// Opt in to debug lint alongside Android test compilation in targeted verification jobs.
if (providers.gradleProperty("lintWithAndroidTests").orNull == "true") {
    tasks.matching { it.name == "compileDebugAndroidTestKotlin" }.configureEach { dependsOn("lintDebug") }
}

// Guard baselines (app/src/test/resources/guards/*.txt, BabApps #402). Fixers never lower a count by hand: the wave
// merger runs `./gradlew tightenGuardBaselines` once after each wave, which re-runs the guard tests in tighten mode and
// rewrites every count down to the current hit count (a count is never raised, a file with no hits is dropped).
val tightenGuardsRequested = gradle.startParameter.taskNames.any { it.endsWith("tightenGuardBaselines") }
tasks.register("tightenGuardBaselines") {
    group = "verification"
    description = "Rewrites every guard baseline count down to the current hit count."
    dependsOn("testDebugUnitTest")
}
tasks.withType<Test>().configureEach {
    val mode = if (tightenGuardsRequested) "tighten" else providers.gradleProperty("guardsMode").orNull
    if (mode != null) systemProperty("guards.mode", mode)
    if (tightenGuardsRequested) {
        filter.includeTestsMatching("*GuardTest")
        outputs.upToDateWhen { false }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

/**
 * Where Room writes its schema JSON.
 *
 * Only [com.baba.callvault.data.transcripts.db.TranscriptDatabase] exports a schema. It must, because
 * it carries real migrations: a transcript costs minutes of device CPU and cannot be regenerated, so
 * that database may never take the destructive fallback the recordings catalog deliberately uses. A
 * migration needs a committed baseline to be written and tested against, and without this argument
 * `exportSchema = true` silently produces nothing.
 *
 * The exported files are committed on purpose — they are the record of every shipped schema.
 */
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

/**
 * Puts the exported schemas where an instrumented test can read them.
 *
 * `MigrationTestHelper` creates a database at an older version by replaying the schema Room itself
 * exported, which means it has to find those files on the device — it reads them from the test
 * APK's assets, not from the project. Without this the helper throws at construction and the
 * migration test cannot run at all.
 */
android.sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")

androidComponents {
    // C169: the typed-task-name guard above cannot see aggregate tasks (assemble, build, bundle) or
    // abbreviations (assembleR). Decide on the variant instead: an agent-flag build has no release
    // variant at all, unless -PagentAbiAllowRelease=true. Flagless builds are untouched.
    beforeVariants(selector().withBuildType("release")) { builder ->
        if (agentFlagsActive && providers.gradleProperty("agentAbiAllowRelease").orNull != "true") {
            builder.enable = false
        }
    }
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            downloadScrcpyServer,
            DownloadAssetTask::outputDir
        )

        variant.sources.assets?.addGeneratedSourceDirectory(
            extractLibphonenumberMetadata,
            ExtractMetadataTask::outputDir
        )
    }
}

aboutLibraries {
    // Gradle sync runs in the Task :app:prepareLibraryDefinitionsDebug and :app:prepareLibraryDefinitionsRelease.
    collect {
        // Define the path configuration files are located in. E.g. additional libraries, licenses to add to the target .json
        // Warning: Please do not use the parent folder of a module as path, as this can result in issues. More details: https://github.com/mikepenz/AboutLibraries/issues/936
        // The path provided is relative to the modules path (not project root)
        configPath = file("../aboutLibrariesConfig")

        // Enable fetching of "remote" licenses.  Uses the API of supported source hosts
        // See https://github.com/mikepenz/AboutLibraries#special-repository-support
        // A `gitHubApiToken` is required for this to work as it fetches information from GitHub's API.
        fetchRemoteLicense = false

        // Enables fetching of "remote" funding information. Uses the API of supported source hosts
        // See https://github.com/mikepenz/AboutLibraries#special-repository-support
        // A `gitHubApiToken` is required for this to work as it fetches information from GitHub's API.
        fetchRemoteFunding = false

    }
    library {
        // Enable the duplication mode, allows to merge, or link dependencies which relate
        duplicationMode = com.mikepenz.aboutlibraries.plugin.DuplicateMode.MERGE
        // Configure the duplication rule, to match "duplicates" with
        // We merge when groupId and license are equal
        duplicationRule = com.mikepenz.aboutlibraries.plugin.DuplicateRule.GROUP
    }
}

// Fails the build when a locale drifts from the base strings. See the script for why.
apply(from = rootProject.file("gradle/translation-coverage.gradle.kts"))

dependencies {

    // Shizuku: an optional second source of shell-uid privileges, for phones that already run it.
    // The app works fully without it — see docs/dev-notes/2026-08-24-shizuku-support-plan.md.
    implementation(libs.shizukuApi)
    implementation(libs.shizukuProvider)
    // AndroidX Core & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.appcompat)

    // Compose Core
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // Compose Tooling
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // AboutLibraries
    implementation(libs.aboutlibraries.core)
    implementation(libs.aboutlibraries.compose.m3)

    // Libphonenumber
    implementation(libs.libphonenumber)

    // WorkManager: reliable background task execution for post-call Drive copy.
    // Pinned STRICTLY (BabApps #576 D11): ForegroundPromotion relies on the 2.10.0 bytecode of Processor, WorkForegroundUpdater and
    // SystemForegroundService (redesign §8). Gradle can downgrade a higher transitive request to 2.10.0. Check dependency
    // compatibility before adding a WorkManager consumer and re-read the bytecode before moving the pin.
    implementation("androidx.work:work-runtime-ktx") { version { strictly("2.10.0") } }
    constraints {
        implementation("androidx.work:work-runtime") { version { strictly("2.10.0") } }
    }
    // The compiler needs the supertype of WorkManager's foreground service to call its getInstance() (ForegroundPromotion, BabApps #576
    // M2). compileOnly: the APK already carries this artifact through work-runtime, so nothing is added to it.
    compileOnly("androidx.lifecycle:lifecycle-service:2.10.0")
    testCompileOnly("androidx.lifecycle:lifecycle-service:2.10.0")

    // Room: the on-device recordings catalog — CallVault's own source of truth for the Home list,
    // so it never depends on a cloud provider's (Google Drive's) eventually-consistent folder listing.
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Spike (Plan 1): in-app ADB over wireless debugging. Candidate transport to replace an external privileged-helper dependency.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    // bcprov is already a runtime transitive dep of libadb-android; we need it at compile time too
    // so SpikeAdbManager can use X509V3CertificateGenerator for self-signed cert generation.
    compileOnly("org.bouncycastle:bcprov-jdk15to18:1.81")
    // The call watch names the hidden android.telephony.PreciseCallState in a listener method (design 2026-12-10 §5.3); never packaged.
    compileOnly(project(":hiddenstubs"))
    // Required by libadb-android for ADB TLS pairing: its SslUtils prefers the bundled
    // Conscrypt (org.conscrypt.OpenSSLProvider) for TLSv1.3 + exportKeyingMaterial. Without it,
    // pairing falls back to the platform Conscrypt and fails on Android 14+/OEM builds with
    // NoSuchMethodException: com.android.org.conscrypt.Conscrypt.exportKeyingMaterial.
    implementation("org.conscrypt:conscrypt-android:2.5.2")

    // Test harness
    testImplementation("junit:junit:4.13.2")
    testImplementation("io.mockk:mockk:1.13.13")
    mockkAgent("io.mockk:mockk:1.13.13")
    testImplementation("org.robolectric:robolectric:4.14")
    testImplementation("androidx.test:core:1.6.1")
    // Compose UI tests on Robolectric (BOM-managed version, no bump): M3DropdownFieldTest.
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // Lets tests exercise code that enqueues work. Without it WorkManager throws "not initialized"
    // the moment a test touches a scheduler, which would otherwise push that code out of test reach.
    testImplementation("androidx.work:work-testing") { version { strictly("2.10.0") } }
    // Virtual time for the few pieces that debounce: a note draft's save can be asserted without
    // sleeping through it. Same version as the runtime coroutines.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    // Instrumented tests — the only way to exercise the whisper.cpp JNI bridge, which a JVM unit
    // test cannot load. Deliberately minimal: runner + JUnit extensions, no UI-testing stack.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    // Test-only (never shipped): lets an instrumented test grant Shizuku permission the way a person
    // does — by tapping Allow in Shizuku's own dialog. Shizuku 13 keeps its grants in its own server,
    // so neither `pm grant` nor UiAutomation.grantRuntimePermission can reach them.
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    // Opens a database at an older schema and runs the real migrations against it, on a real
    // SQLite. The transcripts database has no destructive fallback by design, so a migration that
    // is subtly wrong is a crash on first launch for every user who has ever transcribed a call —
    // and the unit-level drift guard compares SQL, which cannot catch a statement that fails to
    // execute or silently drops rows. Needs the exported schemas, wired into assets below.
    androidTestImplementation(libs.androidx.room.testing)
}
