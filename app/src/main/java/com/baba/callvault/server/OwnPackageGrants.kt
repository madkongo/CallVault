/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger

/** The recorder's two privileged grants, which only ever go to CallVault's own package (W3-G13 section 3.2): no AIDL caller can ask for another. */
internal object OwnPackageGrants {
    private const val TAG = "CV:RecorderServer"

    fun appOp(packageName: String?, opName: String?, userId: Int): Boolean {
        if (packageName.isNullOrBlank() || opName.isNullOrBlank()) {
            AppLogger.e(TAG, "grantAppOp: null arg (package=$packageName op=$opName)")
            return false
        }
        if (packageName != com.baba.callvault.BuildConfig.APPLICATION_ID) {
            AppLogger.w(TAG, "grantAppOp: refused (not CallVault's package)")
            return false
        }
        return PrivilegedGrants.grantAppOp(packageName, opName, userId)
    }

    fun role(roleName: String?, packageName: String?, userId: Int): Boolean {
        if (roleName.isNullOrBlank() || packageName.isNullOrBlank()) {
            AppLogger.e(TAG, "grantRole: null arg (role=$roleName package=$packageName)")
            return false
        }
        if (packageName != com.baba.callvault.BuildConfig.APPLICATION_ID) {
            AppLogger.w(TAG, "grantRole: refused (not CallVault's package)")
            return false
        }
        return PrivilegedGrants.grantRole(roleName, packageName, userId)
    }
}
