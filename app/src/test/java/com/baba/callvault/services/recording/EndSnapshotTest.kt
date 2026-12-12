package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Test

class EndSnapshotTest {
    @Test
    fun `a snapshot wins over a live value a new call has since reset`() {
        assertEquals(true, EndSnapshot.pick(true, false))
        assertEquals(1_234L, EndSnapshot.pick(1_234L, 0L))
    }

    @Test
    fun `without a snapshot the live value is read`() {
        assertEquals(false, EndSnapshot.pick<Boolean>(null, false))
        assertEquals(9L, EndSnapshot.pick<Long>(null, 9L))
    }
}
