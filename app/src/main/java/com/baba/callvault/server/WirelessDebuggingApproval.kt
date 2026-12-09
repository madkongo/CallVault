/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.FailureChain
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** What [WirelessDebuggingApproval.approveCurrentNetwork] did. Sent to the app by name. */
enum class NetworkApproval {
    APPROVED,

    /** `cmd wifi status` named no network, or only placeholders: not on Wi-Fi, or the shell could not read it. */
    NO_WIFI_IDENTITY,

    /** No `adb` system service, or no `allowWirelessDebugging` of a shape we know. */
    UNSUPPORTED,

    FAILED,

    /**
     * Wireless debugging already reads on, so the call was not made: `allowWirelessDebugging` writes `adb_wifi_enabled=1`, and a
     * rewrite of the value it holds restarts adbd on Samsung (BabApps #411). Not an approval: the caller goes on to its own
     * guarded write, which reports "already on" without claiming the switch.
     */
    ALREADY_ON,
}

/** The network Android's "Allow wireless debugging on this network?" prompt asks about. */
data class WifiIdentity(val ssid: String, val bssid: String)

/**
 * Approves the current Wi-Fi network for Wireless debugging, the way the prompt's Allow button does, so
 * Android never shows "Allow wireless debugging on this network?".
 *
 * Runs in the shell-uid recorder process. The prompt's button calls `IAdbManager.allowWirelessDebugging`,
 * guarded only by `MANAGE_DEBUGGING`, which the shell holds (`packages/Shell/AndroidManifest.xml`). Android
 * then switches Wireless debugging on for this network; no prompt needs to be showing (`AdbDebuggingManager`,
 * `MSG_ADBWIFI_ALLOW`). Read from AOSP 16 and 17; see docs/dev-notes/2026-10-21-auto-approve-new-wifi-network.md.
 */
object WirelessDebuggingApproval {

    private const val TAG = "CV:WdApproval"
    private const val CMD = "/system/bin/cmd"
    private const val SETTINGS = "/system/bin/settings"
    private const val GETPROP = "/system/bin/getprop"
    private const val DUMPSYS = "/system/bin/dumpsys"
    private const val ADB_DUMP_HEADER = "ADB MANAGER STATE"

    // The regexes are lazy (rf5, 2026-11-20): one Android's ICU rejects then fails only the function that uses it, with
    // its PatternSyntaxException logged, instead of failing this object's initializer and every approval with it.
    /** The keystore field of `AdbDebuggingManager.dump` as DualDumpOutputStream prints it: `keystore=<file>`. */
    private val KEYSTORE_FIELD by lazy { Regex("(?m)^[ \\t]*keystore=") }
    /**
     * A dump field's name at the start of a line, after its indentation: `name=`. Only lines at the keystore's own
     * indentation are tried, so a 0x0A byte inside binary XML followed by letters and `=` cannot end it (review N15).
     */
    private val FIELD_NAME by lazy { Regex("^[a-z_]+=") }
    /** IndentingPrintWriter's step: a field's parent object closes this much further left. */
    private const val DUMP_INDENT_STEP = 2
    /**
     * A run of colon-joined hex pairs, taken whole so a longer run is never read from inside. The keystore is binary
     * XML on real phones: an address sits between a length byte (or a printable character) and the next token's type
     * byte ('3'), so hex may touch it on either side and only a colon marks it as part of something longer (review
     * N15, OnePlus 9 Pro, Android 14, 2026-11-20). [isBssidRun] keeps the runs that are exactly one address.
     */
    private val COLON_HEX_RUN by lazy { Regex("""[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2})+""") }
    /** `aa:bb:cc:dd:ee:ff`: six pairs and five colons. */
    private const val BSSID_LENGTH = 17
    private const val WD_SETTING = "adb_wifi_enabled"
    private const val TIMEOUT_MS = 10_000L

    /** `settings get global`: a read of one value, far shorter than the 10 s a `settings put` may take. */
    private const val READ_TIMEOUT_MS = 2_000L
    private const val READER_GRACE_MS = 1_000L

    /**
     * Access points this process approved and has not yet seen switched back off (review N15). Process-wide, so the
     * watch's checks and the app's backup check share it.
     */
    private val leftovers = ApprovalLeftovers()

    /** What Android reports when it will not say which network this is. */
    private const val UNKNOWN_SSID = "<unknown ssid>"
    private const val PLACEHOLDER_BSSID = "02:00:00:00:00:00"

    /** `WifiInfo.toString()`: `SSID: "name", BSSID: aa:bb:cc:dd:ee:ff, MAC: …`. The SSID keeps its quotes. */
    private val WIFI_INFO by lazy { Regex("""WifiInfo: SSID: (.*?), BSSID: ([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})""") }

    /**
     * @param alwaysAllow also add the network to Android's trusted list, as ticking "Always allow" does.
     *   False approves this visit only.
     */
    fun approveCurrentNetwork(alwaysAllow: Boolean): NetworkApproval {
        // Read before write (BabApps #411): the call below switches Wireless debugging on as a side effect.
        if (getGlobalSetting(WD_SETTING, READ_TIMEOUT_MS) == "1") {
            AppLogger.i(TAG, "Wireless debugging already reads on; not calling allowWirelessDebugging (it would rewrite the switch)")
            return NetworkApproval.ALREADY_ON
        }
        val identity = currentIdentity()
        if (identity == null) {
            AppLogger.i(TAG, "No Wi-Fi network to approve")
            return NetworkApproval.NO_WIFI_IDENTITY
        }
        val result = approveIdentity(identity, alwaysAllow)
        // G12-B (design W3-G12 §3.3, security M4): never the network's name. This line reaches the recorder's ring and every
        // debug report, and the recorder has no per-install salt to turn a name into a token, so it names nothing.
        if (result == NetworkApproval.APPROVED) {
            AppLogger.i(TAG, "Approved the current Wi-Fi network for Wireless debugging (alwaysAllow=$alwaysAllow)")
        }
        return result
    }

    /**
     * Shizuku mode (review N15): approves the current network always-allow, then puts Wireless debugging back the
     * way it was. See [KeptSwitchApprover]. Returns a [KeptSwitchResult], encoded.
     *
     * @param knownKeys [BssidPrivacy.key]s of access points the app has already had approved.
     * @param salt the app's per-install salt for those keys.
     */
    fun approveKeepingSwitch(knownKeys: Set<String>, salt: String): String =
        keptSwitchApprover().run(knownKeys, salt).encode()

    /** The Shizuku-mode approver, wired to this process's shell commands. */
    fun keptSwitchApprover(): KeptSwitchApprover = KeptSwitchApprover(
        identity = ::currentIdentity,
        trustedBssids = ::readTrustedBssids,
        readWirelessDebugging = ::readWirelessDebugging,
        adbdListensOnTcp = ::adbdListensOnTcp,
        approve = ::approveIdentity,
        writeWirelessDebuggingOff = ::writeWirelessDebuggingOff,
        leftovers = leftovers,
    )

    /**
     * Android's trusted list for Wireless debugging, read through `dumpsys adb`: the shell holds DUMP, and the dump
     * is made by system_server, which reads `/data/misc/adb/adb_temp_keys.xml` itself (`AdbDebuggingManager.dump`,
     * field "keystore", AOSP android14-release). Null when it cannot be read.
     */
    fun readTrustedBssids(): Set<String>? {
        val trusted = runCatching { parseTrustedBssids(runCommand(DUMPSYS, "adb")) }.getOrElse {
            AppLogger.w(TAG, "Could not parse Android's trusted Wi-Fi list: ${FailureChain.describe(it)}")
            return null
        }
        if (trusted == null) AppLogger.w(TAG, "Could not read Android's trusted Wi-Fi list from 'dumpsys adb'")
        return trusted
    }

    /**
     * The access points in a `dumpsys adb` output's keystore (`<wifiAP bssid="…"/>`), lower case. Matches addresses
     * rather than XML, so a keystore written as binary XML (Android 12+) reads the same. Empty when the dump has no
     * keystore (no file yet: nothing trusted); null when the output is not an adb dump at all (refused, failed).
     */
    fun parseTrustedBssids(dump: String?): Set<String>? {
        val section = keystoreText(dump) ?: return null
        return COLON_HEX_RUN.findAll(section).filter { isBssidRun(section, it.range) }.map { it.value.lowercase() }.toSet()
    }

    /** The keystore field's own text in an adb dump (BabApps #554 reads the A17 names from it); empty with no keystore, null for no adb dump. */
    fun keystoreText(dump: String?): String? {
        if (dump == null || !dump.contains(ADB_DUMP_HEADER)) return null
        val start = KEYSTORE_FIELD.find(dump) ?: return ""
        return keystoreSection(dump.substring(start.range.last + 1), start.value.removeSuffix("keystore="))
    }

    /**
     * The keystore field's text: up to the dump's own next line, which is either the next field at the keystore's
     * indentation (`    name=`) or its parent's closing brace alone on a line (`  }`). Anything else that follows a
     * newline is the field's own data: binary XML holds 0x0A bytes. With no such line the rest of the dump is kept.
     */
    private fun keystoreSection(rest: String, indent: String): String {
        val closing = indent.dropLast(DUMP_INDENT_STEP) + "}"
        var lineStart = rest.indexOf('\n')
        while (lineStart >= 0) {
            val next = rest.indexOf('\n', lineStart + 1)
            val line = rest.substring(lineStart + 1, if (next < 0) rest.length else next).removeSuffix("\r")
            val isNextField = line.startsWith(indent) && FIELD_NAME.containsMatchIn(line.substring(indent.length))
            if (line == closing || isNextField) return rest.substring(0, lineStart)
            lineStart = next
        }
        return rest
    }

    /**
     * Exactly six groups, and no colon on either side: `11:22:33:44:55:66:77` or `1:22:33:44:55:66:77` is not an
     * access point. Reading one that is not trusted as trusted would skip its approval and leave Android's prompt.
     */
    private fun isBssidRun(text: String, range: IntRange): Boolean =
        range.last - range.first + 1 == BSSID_LENGTH &&
            text.getOrNull(range.first - 1) != ':' &&
            text.getOrNull(range.last + 1) != ':'

    /**
     * Whether adbd listens on a tcp port: `service.adb.tcp.port` (set when adbd binds, e.g. after `adb tcpip`, which
     * is Shizuku's tcp mode) or `persist.adb.tcp.port` (adbd binds it at start). Either positive is enough.
     */
    fun adbdListensOnTcp(): Boolean =
        isTcpPort(runCommand(GETPROP, "service.adb.tcp.port"), runCommand(GETPROP, "persist.adb.tcp.port"))

    /** `getprop` outputs of the two port properties to "a tcp port is set". */
    fun isTcpPort(servicePort: String?, persistPort: String?): Boolean =
        listOf(servicePort, persistPort).any { (it?.trim()?.toIntOrNull() ?: 0) > 0 }

    /** The network the phone is connected to, as the shell sees it, or null. */
    fun currentIdentity(): WifiIdentity? = parseWifiStatus(runCmdWifiStatus())

    /** Calls `allowWirelessDebugging` for [identity]; any exception is [NetworkApproval.FAILED], logged. */
    fun approveIdentity(identity: WifiIdentity, alwaysAllow: Boolean): NetworkApproval =
        runCatching { callAllow(identity, alwaysAllow) }
            .onFailure { AppLogger.w(TAG, "allowWirelessDebugging failed: ${FailureChain.describe(it)}") }
            .getOrDefault(NetworkApproval.FAILED)

    /**
     * `adb_wifi_enabled` as the shell reads it: 1, 0, or null when it cannot be read. Never set reads as 0, which is
     * how Android itself reads it (`Settings.Global.getInt(…, 0)` in AdbService).
     */
    fun readWirelessDebugging(): Int? = parseSettingValue(runCommand(SETTINGS, "get", "global", WD_SETTING))

    /** `settings get` output to 1, 0 or null (unreadable). */
    fun parseSettingValue(output: String?): Int? = when (output?.trim()) {
        "1" -> 1
        "0", "null" -> 0
        else -> null
    }

    /** `settings get global [key]` as the shell, trimmed, or null when it could not run. For read-before-write only. */
    fun getGlobalSetting(key: String): String? = getGlobalSetting(key, READ_TIMEOUT_MS)

    /** A short bound: this read sits in front of a write the caller already waits for (worst case per app write: see AdbSettingsWriter). */
    fun getGlobalSetting(key: String, timeoutMs: Long): String? = runCommandWithTimeout(arrayOf(SETTINGS, "get", "global", key), timeoutMs)?.trim()

    /**
     * Writes Wireless debugging off, as shell. True when Wireless debugging is off afterwards: the command ran cleanly, OR it
     * already read 0 and nothing was written (BabApps #411). The callers' "..._RESTORED_OFF" outcomes therefore also cover the
     * second case; it is told apart in the log line below.
     */
    fun writeWirelessDebuggingOff(): Boolean {
        if (getGlobalSetting(WD_SETTING) == "0") {
            AppLogger.i(TAG, "'$WD_SETTING' already reads 0: nothing written; counted as restored off")
            return true
        }
        val run = execute(arrayOf(SETTINGS, "put", "global", WD_SETTING, "0"), TIMEOUT_MS)
        val ok = run != null && run.first == 0 && run.second.isBlank()
        if (!ok) AppLogger.w(TAG, "'settings put global $WD_SETTING 0' did not succeed: ${run?.second?.trim() ?: "did not finish"}")
        return ok
    }

    /**
     * `settings put global [key] [value]` as the shell, with the exit code and output, or null when it could not run or
     * did not finish. Only [DebuggingSettingWrite] calls this, after it has checked the key and the value.
     */
    fun putGlobalSetting(key: String, value: String): Pair<Int, String>? =
        execute(arrayOf(SETTINGS, "put", "global", key, value), TIMEOUT_MS)

    /** `cmd deviceidle whitelist +[packageName]` as the shell: exit code and output, or null when it could not run or finish. Only [BatteryAllowListWrite] calls this. */
    fun addToBatteryAllowList(packageName: String): Pair<Int, String>? =
        execute(arrayOf("cmd", "deviceidle", "whitelist", "+$packageName"), TIMEOUT_MS)

    /** The network `cmd wifi status` reports as connected, or null when there is none it will name. */
    fun parseWifiStatus(output: String): WifiIdentity? {
        val match = WIFI_INFO.find(output) ?: return null
        val ssid = match.groupValues[1].trim()
        val bssid = match.groupValues[2].lowercase()
        if (ssid.isEmpty() || ssid == UNKNOWN_SSID || ssid == "\"\"") return null
        if (bssid == PLACEHOLDER_BSSID) return null
        return WifiIdentity(ssid = ssid, bssid = bssid)
    }

    /**
     * The argument list for the shape of `allowWirelessDebugging` this phone has, or null for one we do not
     * know. Android 11-16: `(boolean alwaysAllow, String bssid)`. Android 17: `(boolean, String bssid, String ssid)`.
     */
    /** BabApps #554: how many arguments this phone's allow takes (2 on 11-16, 3 on 17); null for a shape we do not know. */
    fun allowShape(adbManager: Any): Int? =
        adbManager.javaClass.methods.filter { it.name == "allowWirelessDebugging" }.map { it.parameterCount }.firstOrNull { it == 2 || it == 3 }

    fun argumentsFor(parameterCount: Int, identity: WifiIdentity, alwaysAllow: Boolean): Array<Any>? =
        when (parameterCount) {
            2 -> arrayOf(alwaysAllow, identity.bssid)
            3 -> arrayOf(alwaysAllow, identity.bssid, identity.ssid)
            else -> null
        }

    /** The `adb` system service as an IAdbManager proxy; null when there is no such service (BabApps #554 reads it too). */
    fun adbManager(): Any? {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "adb")
        if (binder == null) {
            AppLogger.w(TAG, "No adb system service")
            return null
        }
        return Class.forName("android.debug.IAdbManager\$Stub")
            .getMethod("asInterface", Class.forName("android.os.IBinder"))
            .invoke(null, binder)
    }

    private fun callAllow(identity: WifiIdentity, alwaysAllow: Boolean): NetworkApproval {
        val adbManager = adbManager() ?: return NetworkApproval.UNSUPPORTED
        val method = adbManager.javaClass.methods
            .filter { it.name == "allowWirelessDebugging" }
            .firstOrNull { argumentsFor(it.parameterCount, identity, alwaysAllow) != null }
        if (method == null) {
            AppLogger.w(TAG, "allowWirelessDebugging has no shape we know")
            return NetworkApproval.UNSUPPORTED
        }
        method.invoke(adbManager, *argumentsFor(method.parameterCount, identity, alwaysAllow)!!)
        return NetworkApproval.APPROVED
    }

    private fun runCmdWifiStatus(): String = runCommand(CMD, "wifi", "status").orEmpty()

    /** Output of a shell command, or null when it could not run or did not finish in time. */
    private fun runCommand(vararg command: String): String? = runCommandWithTimeout(arrayOf(*command), TIMEOUT_MS)

    /** Output of [command], or null when it could not run or did not finish within [timeoutMs] (then it is killed). */
    fun runCommandWithTimeout(command: Array<String>, timeoutMs: Long): String? = execute(command, timeoutMs)?.second

    /**
     * Runs [command] with a hard [timeoutMs]: the output is read on its own thread, so a command that never closes
     * its output cannot hold the caller (the Wi-Fi watch's one thread) past the timeout. Exit code and output, or null.
     */
    private fun execute(command: Array<String>, timeoutMs: Long): Pair<Int, String>? = runCatching {
        val process = ChildEnv.of(ProcessBuilder(*command)).redirectErrorStream(true).start()
        val output = AtomicReference<String?>(null)
        val reader = Thread {
            runCatching { output.set(process.inputStream.bufferedReader().use { it.readText() }) }
        }.apply { isDaemon = true; name = "cv-shell-read"; start() }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            AppLogger.w(TAG, "'${command.joinToString(" ")}' did not finish in $timeoutMs ms; stopped")
            return@runCatching null
        }
        reader.join(READER_GRACE_MS)
        process.exitValue() to (output.get() ?: return@runCatching null)
    }.getOrElse {
        AppLogger.w(TAG, "'${command.joinToString(" ")}' could not run: ${FailureChain.describe(it)}")
        null
    }
}
