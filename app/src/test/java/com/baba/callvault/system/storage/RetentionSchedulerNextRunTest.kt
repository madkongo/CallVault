package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

/** BabApps #426: the unstar check and the scheduler share one next-run computation. */
class RetentionSchedulerNextRunTest {

    private fun at(day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        Calendar.getInstance().apply { clear(); set(2026, Calendar.NOVEMBER, day, hour, minute, second) }.timeInMillis

    @Test fun `a time still ahead today runs today`() =
        assertEquals(at(26, 11, 30), RetentionScheduler.nextRunMillis(at(26, 10, 0), 11, 30))

    @Test fun `a time already past runs tomorrow`() =
        assertEquals(at(27, 3, 0), RetentionScheduler.nextRunMillis(at(26, 10, 0), 3, 0))

    @Test fun `the exact minute runs tomorrow`() =
        assertEquals(at(27, 10, 0), RetentionScheduler.nextRunMillis(at(26, 10, 0), 10, 0))
}
