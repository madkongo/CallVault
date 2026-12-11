/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #497: who owns a USB debugging that is on after the restorer's turn-on. */
class UsbOwnerMarkTest {
    @Test fun anAutomaticWriteThatLandedIsOurs() = assertEquals(UsbOwnerMark.Action.MARK_OURS, UsbOwnerMark.afterTurnOn(automatic = true, written = true))
    @Test fun anAutomaticCallThatFoundItAlreadyOnProvesNothing() = assertEquals(UsbOwnerMark.Action.NONE, UsbOwnerMark.afterTurnOn(automatic = true, written = false))
    @Test fun theUsersTapMakesItTheirs() {
        assertEquals(UsbOwnerMark.Action.CLEAR, UsbOwnerMark.afterTurnOn(automatic = false, written = true))
        assertEquals(UsbOwnerMark.Action.CLEAR, UsbOwnerMark.afterTurnOn(automatic = false, written = false))
    }
}
