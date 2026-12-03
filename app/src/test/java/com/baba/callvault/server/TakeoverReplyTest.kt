package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TakeoverReplyTest {
    @Test
    fun `every code round-trips`() {
        for (c in TakeoverCode.entries) {
            val r = if (c == TakeoverCode.TAKEN) TakeoverReply(c, 48_000, 2) else TakeoverReply(c)
            assertEquals(r, TakeoverReply.parse(r.encode()))
        }
        val u = TakeoverReply(TakeoverCode.RELEASE_UNPROVEN, why = ProofCode.STILL_LISTED)
        assertEquals(u, TakeoverReply.parse(u.encode()))
    }

    @Test
    fun `anything unknown, malformed or too long is null, never TAKEN`() {
        listOf(null, "", "TAKEN", "v2;TAKEN;rate=48000;ch=2", "v1;NOPE", "v1;TAKEN", "v1;TAKEN;rate=0;ch=2", "v1;TAKEN;rate=48000;ch=3",
            "v1;TAKEN;rate=x;ch=2", "v1;REFUSED_BUSY;why=NOPE", "v1;REFUSED_BUSY;zzz=1", "v1;TAKEN;rate=48000;ch=2;" + "x".repeat(100),
        ).forEach { assertNull("'$it'", TakeoverReply.parse(it)) }
    }

    @Test
    fun `a refusal never carries a shape`() {
        assertEquals("v1;REFUSED_NOT_OPEN", TakeoverReply.refused(TakeoverCode.REFUSED_NOT_OPEN).encode())
    }
}
