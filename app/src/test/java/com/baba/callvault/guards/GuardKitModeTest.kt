package com.baba.callvault.guards

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GuardKitModeTest {
    @Test
    fun aBaselineWritingModeIsRefusedWhenCiIsSet() {
        assertNotNull(GuardKit.modeProblem("seed", "true"))
        assertNotNull(GuardKit.modeProblem("tighten", "1"))
    }

    @Test
    fun noModeOrNoCiIsFine() {
        assertNull(GuardKit.modeProblem("", "true"))
        assertNull(GuardKit.modeProblem("seed", null))
        assertNull(GuardKit.modeProblem("seed", ""))
    }

    @Test
    fun seedNeverOverwritesAnExistingBaseline() {
        assertNotNull(GuardKit.seedProblem("CancellationSwallow", exists = true))
        assertNull(GuardKit.seedProblem("NewGuard", exists = false))
    }
}
