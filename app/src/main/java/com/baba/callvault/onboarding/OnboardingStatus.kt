/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.onboarding

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.ui.viewmodels.AppNavigationViewModel

/**
 * OnboardingStatus aggregates all permission and setup states needed for the app to operate.
 *
 * Used by [AppNavigationViewModel] to decide which screen to show
 */
object OnboardingStatus {

    /** The router's four places; `AppNavigationScreen.resolveScreen` maps each to its screen. */
    enum class Route { DISCLAIMER, PERMISSIONS, WIZARD, HOME }

    /**
     * An object that contains the state of every prerequisite (permissions) the app requires to work.
     *
     * @param disclaimerAccepted        True if the user has accepted the app disclaimer.
     * @param notificationsGranted      True if the app can post notifications.
     * @param contactsGranted           True if READ_CONTACTS is granted.
     * @param phoneStateGranted         True if READ_PHONE_STATE is granted.
     * @param callLogGranted            True if the app has permission to access the call log.
     * @param batteryExempted           True if the app is on the battery-optimisation whitelist.
     * @param adbConnected              True if CallVault's embedded ADB connection is established
     *                                  (paired once + connected). Replaces the old privileged-helper gate.
     * @param wizardCompleted           True if the one-time post-onboarding setup wizard has been finished.
     *                                  This is a SEPARATE gate AFTER [isComplete] (permissions) — it is
     *                                  intentionally NOT folded into [isComplete].
     */
    data class Status(
        val disclaimerAccepted: Boolean,
        val notificationsGranted: Boolean,
        val contactsGranted: Boolean,
        val phoneStateGranted: Boolean,
        val callLogGranted: Boolean,
        val batteryExempted: Boolean,
        val adbConnected: Boolean,
        val wizardCompleted: Boolean
    ) {
        /**
         * Where the user belongs (design W3-G08 §3.1, N2-075). After setup (wizard done) a permission taken away no longer locks the user
         * out: Home shows it, in the tone of what it breaks. Only the transport (pairing), without which nothing records and which Home
         * cannot fix, sends the user back to the setup list, which is then the repair form.
         */
        fun route(): Route = when {
            !disclaimerAccepted -> Route.DISCLAIMER
            wizardCompleted -> if (adbConnected) Route.HOME else Route.PERMISSIONS
            !isComplete() -> Route.PERMISSIONS
            else -> Route.WIZARD
        }

        /** The share target's question: the router's own answer is Home. */
        fun isAppSetUp(): Boolean = route() == Route.HOME

        /**
         * Returns true only when every prerequisite is satisfied, including the disclaimer. First setup climbs this; after setup, see [route].
         */
        fun isComplete(): Boolean {
            // Recording-folder selection moved out of onboarding into the in-app settings wizard, and its SAF query
            // is gone from this main-thread read (N2-131).
            return disclaimerAccepted &&
                notificationsGranted &&
                contactsGranted &&
                phoneStateGranted &&
                callLogGranted &&
                batteryExempted &&
                adbConnected
        }
    }

    /**
     * Reads the current state of permissions and other requirements and returns a [Status] data class/object.
     *
     * @param context     App context used for permission checks, SAF folder validation and other context based checks.
     * @param preferences The app-wide [AppPreferences] to perform checks based on user app settings.
     * @return A fully populated [Status] reflecting the current device state.
     */
    fun getStatus(context: Context, preferences: AppPreferences): Status {
        return Status(
            disclaimerAccepted       = preferences.isDisclaimerAccepted(),
            notificationsGranted     = PermissionChecks.hasNotificationPermission(context),
            contactsGranted          = PermissionChecks.hasContactsPermission(context),
            phoneStateGranted        = PermissionChecks.hasPhoneStatePermission(context),
            callLogGranted           = PermissionChecks.hasCallLogPermission(context),
            batteryExempted          = PermissionChecks.hasBatteryExemption(context),
            // Embedded-ADB is the privileged transport. Onboarding is satisfied once the user has paired (a
            // persisted flag) — not only while a live connection exists, since a connection is
            // per-process and would otherwise force re-onboarding on every launch. The live
            // connection is (re)established lazily by the recording path and on app start. No live
            // isConnected term here (C85): it takes libadb's lock, which pairing holds for the whole
            // exchange, and this runs on the main thread. Every successful connect persists the flag.
            // In Shizuku mode there is nothing to pair, so this step is satisfied by the choice
            // itself; otherwise onboarding would never complete and the app would loop on setup.
            adbConnected             = preferences.isPrivilegedTransportSetUp(),
            wizardCompleted          = preferences.isWizardCompleted()
        )
    }
}
