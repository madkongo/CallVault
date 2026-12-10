/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server.callwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** rv-callwatch-build-gp H5 (design §5.5 r4 M2): the end rule's Telecom read counts managed (carrier) calls only. */
class CarrierSignalsManagedTest {
    @Suppress("unused", "UNUSED_PARAMETER")
    class VoipUp {
        fun isInCall(pkg: String?, feature: String?): Boolean = true
        fun isInManagedCall(pkg: String?, feature: String?): Boolean = false
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    class CarrierUp {
        fun isInCall(pkg: String?, feature: String?): Boolean = true
        fun isInManagedCall(pkg: String?, feature: String?): Boolean = true
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    class OnlyInCall { fun isInCall(pkg: String?): Boolean = true }

    @Test fun `a self-managed VoIP call is not a carrier call`() = assertEquals(false, CarrierSignals.managedUp(VoipUp()))

    @Test fun `a managed call is up`() = assertEquals(true, CarrierSignals.managedUp(CarrierUp()))

    @Test fun `no managed read is unreadable, never isInCall`() = assertNull(CarrierSignals.managedUp(OnlyInCall()))

    @Test fun `no service is unreadable`() = assertNull(CarrierSignals.managedUp(null))
}
