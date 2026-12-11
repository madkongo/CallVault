/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.data.voip

import android.content.Intent
import android.content.pm.PackageManager

/**
 * Whether a package says it places Telecom calls (G03-C, design §4.1 rule 1; measured on the OP9, D4-pre, 2026-11-26): it declares
 * an `android.telecom.ConnectionService` or requests MANAGE_OWN_CALLS. Found by what the package declares, never by brand.
 *
 * A declaration only says the app CAN place Telecom calls; a voice room or an AI chat of the same app is not one, so the
 * normal-mode judge also needs a live Telecom call (see VoipNormalModePolicy). An unreadable package reads as "does not declare":
 * nothing was detected then, which is exactly what 2.5.1 did.
 */
object VoipTelecomDeclared {

    const val CONNECTION_SERVICE_ACTION = "android.telecom.ConnectionService"
    const val MANAGE_OWN_CALLS = "android.permission.MANAGE_OWN_CALLS"

    /** Needs the `<queries>` entry for [CONNECTION_SERVICE_ACTION] (Android 11+ package visibility). */
    @Suppress("DEPRECATION")
    fun declaresConnectionService(pm: PackageManager, pkg: String): Boolean = runCatching {
        pm.queryIntentServices(Intent(CONNECTION_SERVICE_ACTION).setPackage(pkg), 0).isNotEmpty()
    }.getOrDefault(false)

    fun declaresManageOwnCalls(pm: PackageManager, pkg: String): Boolean = runCatching {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS).requestedPermissions?.contains(MANAGE_OWN_CALLS) == true
    }.getOrDefault(false)

    fun declares(pm: PackageManager, pkg: String): Boolean = declaresConnectionService(pm, pkg) || declaresManageOwnCalls(pm, pkg)
}
