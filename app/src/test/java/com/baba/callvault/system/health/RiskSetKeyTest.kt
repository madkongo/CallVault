package com.baba.callvault.system.health

import org.junit.Assert.assertEquals
import org.junit.Test

/** G12-A3 round 2 (review L9): a new notice-eligible reason must be added to RiskSetKey, or its line would say "other". */
class RiskSetKeyTest {

    @Test
    fun `every notice-eligible reason has a place in the key, and the full set names them all`() {
        val eligible = RiskReason.values().filter { it.inNotice }
        assertEquals("add the new reason to RiskSetKey", RiskSetKey.ALL_THREE.toString(), eligible.joinToString(",") { it.name })
        assertEquals(RiskSetKey.ALL_THREE, RiskSetKey.of(eligible))
    }

    @Test
    fun `the empty set is none and a set that is not listed is other`() {
        assertEquals("none", RiskSetKey.of(emptyList()).toString())
        assertEquals("BACKGROUND_RESTRICTED", RiskSetKey.of(listOf(RiskReason.BACKGROUND_RESTRICTED)).toString())
        assertEquals("other", RiskSetKey.of(listOf(RiskReason.NOTIFICATIONS_OFF)).toString())
    }
}
