/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Intent
import android.content.pm.ResolveInfo
import android.os.IBinder

/**
 * Who answers the developer-settings intent, asked IN PROCESS by the recorder (BabApps #484 A2, design W3-G12B2 §3.2): one binder transaction
 * to the package manager it can already reach, no process spawn, once per Wireless-debugging CHANGE. The package name never leaves the
 * recorder: the record says only [WdWatchRecord.FOCUS_DEVSETTINGS], [WdWatchRecord.FOCUS_OTHER] or [WdWatchRecord.FOCUS_UNKNOWN].
 */
internal object DevSettingsQuery {

    private const val MATCH_DEFAULT_ONLY = 0x00010000
    private const val USER_0 = 0
    private const val ACTION = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"

    /** The packages that answer the intent, or null when the query threw, was refused or answered nothing (never an empty "no"). */
    fun packages(): Set<String>? = runCatching { query() }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun query(): Set<String> {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "package") as? IBinder
            ?: throw IllegalStateException("no package service")
        val manager = Class.forName("android.content.pm.IPackageManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: throw IllegalStateException("no package manager")
        // queryIntentActivities(Intent, String resolvedType, long flags, int userId) from Android 13, with int flags before it.
        val method = manager.javaClass.methods.firstOrNull { it.name == "queryIntentActivities" && it.parameterTypes.size == 4 }
            ?: throw NoSuchMethodException("IPackageManager.queryIntentActivities(Intent, String, flags, int)")
        val flags: Any = if (method.parameterTypes[2] == Long::class.javaPrimitiveType) MATCH_DEFAULT_ONLY.toLong() else MATCH_DEFAULT_ONLY
        val slice = method.invoke(manager, Intent(ACTION), null, flags, USER_0) ?: throw IllegalStateException("no answer")
        val list = slice.javaClass.getMethod("getList").invoke(slice) as? List<*> ?: throw IllegalStateException("no list")
        return list.mapNotNull { (it as? ResolveInfo)?.activityInfo?.packageName }.toSet()
    }
}

/** The focus token of a record for the package in front at a change, given who answers the intent ([DevSettingsQuery.packages]). */
internal object WdFocusToken {
    fun of(frontPackage: String, settingsPackages: Set<String>?): String = when {
        settingsPackages == null -> WdWatchRecord.FOCUS_UNKNOWN
        frontPackage in settingsPackages -> WdWatchRecord.FOCUS_DEVSETTINGS
        else -> WdWatchRecord.FOCUS_OTHER
    }
}
