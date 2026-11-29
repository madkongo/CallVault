package com.baba.callvault.integrations.adb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairAgainGateTest {
    @Test fun `no Wi-Fi stops the pairing start and says so`() {
        assertFalse(PairAgain.mayStart(WifiState.NOT_CONNECTED))
    }

    @Test fun `connected Wi-Fi starts pairing`() {
        assertTrue(PairAgain.mayStart(WifiState.CONNECTED))
    }

    @Test fun `an unreadable Wi-Fi state does not block the user`() {
        assertTrue(PairAgain.mayStart(WifiState.UNKNOWN))
    }
}
