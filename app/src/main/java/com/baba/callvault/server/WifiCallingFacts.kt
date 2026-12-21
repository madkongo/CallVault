/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult

/** How a carrier call is carried, as Telecom lists it (BabApps #695). */
enum class WifiTransport { WIFI, MOBILE, UNKNOWN }

/** Why the transport reads what it reads. A closed list, logged as it is; the app adds the reasons only it can know (no recorder, a timeout). */
enum class WifiWhy {
    PROP_WIFI, NO_PROP_WIFI, MIXED, APP_CALL_LISTED, NO_CARRIER_CALL, NO_PROPS, TELECOM_UNREAD, TELECOM_TIMEOUT, TELECOM_BUSY, FORMAT,
    RECORDER_DOWN, RECORDER_NO_ANSWER, TIMED_OUT, BUSY, BAD_ANSWER, READ_THREW, NOT_READ,
}

/**
 * The recorder's two Wi-Fi Calling reads (BabApps #695), as named dumps of [RecorderServiceImpl.diagnosticDump]. Run as the shell user, which holds
 * READ_PRIVILEGED_PHONE_STATE: the app cannot read either.
 *
 * - [CALL_KEY]: is the live carrier call a Wi-Fi call? Telecom's `prop=[…]` holds `wifi` (Connection.PROPERTY_WIFI) for a call the phone's own
 *   telephony carries over Wi-Fi. It is the call's own property, so a VoLTE call never reads WIFI. Read from `dumpsys telecom`, bounded, and parsed
 *   HERE: only the codes leave (the dump holds phone numbers). Answer `v1;transport=<WifiTransport>;why=<WifiWhy>`.
 * - [SETTING_KEY]: the phone's Wi-Fi Calling setting as Android's IMS layer reports it, for the report only (never a decision input). Answer
 *   `setting=on|off|unknown(<why>) pref=<mode>|unknown(<why>) registered=yes|no|unknown(<why>)`.
 *
 * An older recorder does not know the keys and answers null: the app reads that as UNKNOWN, and nothing switches.
 */
/**
 * Telecom's short names for a call's properties (`Connection.propertiesToStringShort`), as a closed set: a MOBILE answer names the words the call DID
 * carry, so a Samsung that marks Wi-Fi another way shows up in a report (BabApps #695 review r1). Any word this build does not know is [NEW_WORD]; the text never leaves.
 */
enum class TelecomProp(val word: String) {
    HD("HD"), WIFI("wifi"), GEN_CONF("gen_conf"), EXTERNAL("xtrnl"), PRIVACY("priv"), RTT("rtt"), ECALL("ecall"), REMOTE_HOSTED("remote_hst"),
    ADHOC_CONF("adhoc_conf"), DOWNGRADED_CONF("dngrd_conf"), ASSISTED_DIAL("a_dial"), CROSS_SIM("xsim"), ECBM("ecbm"), NEW_WORD("");

    companion object {
        const val MAX = 6
        fun of(words: List<String>): List<TelecomProp> =
            words.map { w -> entries.firstOrNull { it != NEW_WORD && it.word == w } ?: NEW_WORD }.distinct().take(MAX)
    }
}

internal object WifiCallingFacts {
    const val CALL_KEY = "wifi_call_transport"
    const val SETTING_KEY = "wifi_calling_setting"

    fun answer(
        key: String,
        telecomDump: (Long) -> BoundedResult<String> = ::readTelecom,
        setting: () -> String = ::readSetting,
    ): String? = when (key) {
        CALL_KEY -> runCatching { telecomDump(VoipCallCandidates.TELECOM_CAP_MS) }.getOrElse { BoundedResult.Threw(it) }.let { r ->
            val text = (r as? BoundedResult.Done)?.value
            val transport = when (r) {
                BoundedResult.TimedOut -> WifiTransport.UNKNOWN to WifiWhy.TELECOM_TIMEOUT
                BoundedResult.Busy -> WifiTransport.UNKNOWN to WifiWhy.TELECOM_BUSY
                else -> callTransport(text)
            }
            encode(transport, if (transport.first == WifiTransport.MOBILE) TelecomProp.of(TelecomCalls.carrierPropWords(text)) else emptyList())
        }
        SETTING_KEY -> runCatching(setting).getOrElse { "setting=unknown(${it.javaClass.simpleName}) pref=unknown(-) registered=unknown(-)" }
        else -> null
    }

    /**
     * Its own slot (review r1 M4): the VoIP judge's Telecom read cannot keep it Busy. The slot's cap is the 400 ms of every Telecom read here; the process
     * itself is given a little longer, so a slow dump reads as TELECOM_TIMEOUT, never as "no Wi-Fi property".
     */
    private fun readTelecom(capMs: Long): BoundedResult<String> =
        BoundedCall.run(BoundedName.WIFI_TELECOM, capMs) { BoundedProcess.runText(arrayOf(SHELL, "-c", "dumpsys telecom"), capMs + PROCESS_SLACK_MS, TAG) }

    private const val TAG = "CV:WifiFacts"
    private const val SHELL = "/system/bin/sh"
    private const val PROCESS_SLACK_MS = 200L

    fun encode(r: Pair<WifiTransport, WifiWhy>, props: List<TelecomProp> = emptyList()) =
        "v1;transport=${r.first.name};why=${r.second.name}" + if (props.isEmpty()) "" else ";props=" + props.joinToString(",") { it.name }

    /**
     * Proven only when every ongoing carrier (not self-managed) call carries `wifi` and no app call is listed: an app call listed beside it makes the
     * audio mode ambiguous. Anything unread or unclear is UNKNOWN, never MOBILE.
     */
    fun callTransport(dump: String?): Pair<WifiTransport, WifiWhy> {
        if (dump == null) return WifiTransport.UNKNOWN to WifiWhy.TELECOM_UNREAD
        val parsed = TelecomCalls.parse(dump)
        return when (val r = parsed.result) {
            TelecomCalls.Result.Unread -> WifiTransport.UNKNOWN to if (parsed.formatMismatch) WifiWhy.FORMAT else WifiWhy.TELECOM_UNREAD
            TelecomCalls.Result.Empty -> WifiTransport.UNKNOWN to WifiWhy.NO_CARRIER_CALL
            is TelecomCalls.Result.Read -> transportOf(r.calls.filter { it.ongoing })
        }
    }

    private fun transportOf(calls: List<TelecomCalls.Call>): Pair<WifiTransport, WifiWhy> {
        if (calls.any { it.selfManaged == null || it.wifi == null }) return WifiTransport.UNKNOWN to WifiWhy.NO_PROPS
        if (calls.any { it.selfManaged == true }) return WifiTransport.UNKNOWN to WifiWhy.APP_CALL_LISTED
        if (calls.isEmpty()) return WifiTransport.UNKNOWN to WifiWhy.NO_CARRIER_CALL
        return when {
            calls.all { it.wifi == true } -> WifiTransport.WIFI to WifiWhy.PROP_WIFI
            calls.none { it.wifi == true } -> WifiTransport.MOBILE to WifiWhy.NO_PROP_WIFI
            else -> WifiTransport.UNKNOWN to WifiWhy.MIXED
        }
    }

    /** One field, or `unknown(<why>)`: each read on its own, so one refused method never hides the others. */
    private fun field(read: () -> String): String = runCatching(read).getOrElse { "unknown(${it.javaClass.simpleName})" }

    /** The IMS view through ITelephony (hidden API, reached by reflection as the shell). The default voice subscription from ISub. */
    private fun readSetting(): String {
        val phone = service("phone", com.android.internal.telephony.ITelephony.Stub::class.java) ?: return "setting=unknown(no phone service) pref=unknown(no phone service) registered=unknown(no phone service)"
        val sub = runCatching { defaultVoiceSub() }.getOrNull()
        if (sub == null || sub < 0) return "setting=unknown(no voice subscription) pref=unknown(no voice subscription) registered=unknown(no voice subscription)"
        val setting = field { if (call(phone, "isVoWiFiSettingEnabled", sub) as Boolean) "on" else "off" }
        val pref = field { modeName(call(phone, "getVoWiFiModeSetting", sub) as Int) }
        val registered = field { if (call(phone, "isWifiCallingAvailable", sub) as Boolean) "yes" else "no" }
        return "setting=$setting pref=$pref registered=$registered"
    }

    private fun modeName(mode: Int): String = when (mode) {
        0 -> "WIFI_ONLY"
        1 -> "CELLULAR_PREFERRED"
        2 -> "WIFI_PREFERRED"
        else -> "other$mode"
    }

    private fun defaultVoiceSub(): Int? {
        val isub = service("isub", com.android.internal.telephony.ISub.Stub::class.java) ?: return null
        val m = isub.javaClass.methods.firstOrNull { it.name == "getDefaultVoiceSubId" && it.parameterTypes.isEmpty() } ?: return null
        return m.invoke(isub) as? Int
    }

    /** The service's hidden interface, through the binder lookup the call watch already uses; null when there is none (said by the caller as unknown). */
    private fun service(name: String, stub: Class<*>): Any? = runCatching {
        AppStartBinderSender.systemService(name)?.let { stub.getMethod("asInterface", IBinder::class.java).invoke(null, it) }
    }.getOrNull()

    /** The method named [name] whose first parameter is the subscription id; any further String is the shell's package, anything else null. */
    private fun call(target: Any, name: String, sub: Int): Any? {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType }
            ?: throw NoSuchMethodException(name)
        val args: List<Any?> = m.parameterTypes.mapIndexed { i, t -> if (i == 0) sub else if (t == String::class.java) "com.android.shell" else null }
        return try { m.invoke(target, *args.toTypedArray()) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException ?: e }
    }
}
