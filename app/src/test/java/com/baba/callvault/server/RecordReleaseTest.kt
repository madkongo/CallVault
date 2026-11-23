package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RecordReleaseTest {
    @Test
    fun `a throwing stop still reaches release`() {
        var released = 0
        val err = RecordRelease.run({ error("stop failed") }, { released++ })
        assertEquals(1, released)
        assertNull("a stop failure is not a release failure", err)
    }

    @Test
    fun `a throwing release is reported`() {
        val err = RecordRelease.run({ }, { error("release failed") })
        assertNotNull(err)
        assertEquals("release failed", err!!.message)
    }

    @Test
    fun `a clean release reports nothing`() {
        assertNull(RecordRelease.run({ }, { }))
    }
}
