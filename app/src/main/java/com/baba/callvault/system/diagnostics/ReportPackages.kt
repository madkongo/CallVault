/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/**
 * The package names the system report may print (G12-B, design W3-G12 §3.9; security, sound pieces): ours, `android`,
 * `com.android.shell`, and the calling apps CallVault knows. Any other installed app is an inventory item of the user's
 * phone and is printed as `another app (uid <n>)` or `<pkg>`.
 */
object ReportPackages {

    /**
     * Calling apps whose call audio CallVault records or reads (VoIP capture and the phone's own call stack). A fixed list:
     * a package is named in a report only when it is here.
     */
    val KNOWN_CALLING_APPS: Set<String> = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms", "com.viber.voip",
        "com.skype.raider", "com.microsoft.teams", "us.zoom.videomeetings", "com.google.android.apps.tachyon",
        "com.facebook.orca", "jp.naver.line.android", "com.discord", "com.google.android.dialer", "com.android.dialer",
        "com.samsung.android.dialer", "com.android.phone", "com.android.server.telecom",
        // Variants of the calling apps above (round 2, L6): the web build, Telegram X, Molly, imo, WeChat, Instagram, Meet.
        "org.telegram.messenger.web", "org.thunderdog.challegram", "im.molly.app", "com.imo.android.imoim", "com.tencent.mm",
        "com.instagram.android", "com.google.android.apps.meetings",
    )

    private val ALWAYS = setOf("android", "com.android.shell")

    /** Every package the report may name, ours included. */
    fun kept(ourPackage: String): Set<String> =
        KNOWN_CALLING_APPS + ALWAYS + ourPackage + "$ourPackage:drive" + "$ourPackage:recorder"

    /** Whether [pack] may be printed: ours (or one of our processes), `android`, `com.android.shell`, a known calling app. */
    fun isKept(pack: String, ourPackage: String): Boolean =
        pack == ourPackage || pack.startsWith("$ourPackage:") || pack in ALWAYS || pack in KNOWN_CALLING_APPS

    /** [pack] as a dumpsys section prints it: itself when kept, else `another app (uid <uid>)`. */
    fun shown(pack: String, uid: String, ourPackage: String): String =
        if (isKept(pack, ourPackage) || pack == "?") pack else "another app (uid $uid)"
}
