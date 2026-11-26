package com.baba.callvault.system.storage

import com.baba.callvault.system.storage.UnstarWording.Where
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #426: which constraint parts and which place the dialog names, from settings only. */
class UnstarWordingTest {
    private fun ask(dev: Int = 0, drv: Int = 0, cap: Boolean = false, age: Long = 90, local: Boolean = false) =
        UnstarRisk.Verdict(UnstarRisk.Kind.ASK, dev, drv, cap, age, local)

    private fun parts(v: UnstarRisk.Verdict) = UnstarWording.of(v)

    @Test fun `device period only is this phone`() {
        val p = parts(ask(dev = 30))
        assertEquals(Triple(30, 0, false), Triple(p.device, p.drive, p.cap))
        assertEquals(Where.PHONE, p.where)
        assertEquals(90L, p.ageDays)
    }

    @Test fun `Drive period only is Google Drive`() = assertEquals(Where.DRIVE, parts(ask(drv = 60)).where)

    @Test fun `cap only is this phone`() = assertEquals(Where.PHONE, parts(ask(cap = true)).where)

    @Test fun `device and Drive is both`() = assertEquals(Where.BOTH, parts(ask(dev = 30, drv = 60)).where)

    @Test fun `device and cap is this phone`() = assertEquals(Where.PHONE, parts(ask(dev = 30, cap = true)).where)

    @Test fun `Drive and cap is both`() = assertEquals(Where.BOTH, parts(ask(drv = 60, cap = true)).where)

    @Test fun `all three is both`() {
        val p = parts(ask(dev = 30, drv = 60, cap = true))
        assertEquals(Where.BOTH, p.where)
        assertTrue(p.cap)
    }

    @Test fun `the age is hidden when only the cap applies`() = assertNull(parts(ask(cap = true, age = 0)).ageDays)

    @Test fun `the age is shown when a period applies`() = assertEquals(12L, parts(ask(dev = 30, age = 12)).ageDays)

    @Test fun `a Drive period on a Drive-only row in device-only mode shows the only-copy line`() =
        assertTrue(parts(ask(drv = 365, local = true)).mayBeOnlyCopy)

    @Test fun `a Drive period in Drive mode shows the only-copy line`() = assertTrue(parts(ask(drv = 60, local = false)).mayBeOnlyCopy)

    @Test fun `a device period shows the only-copy line in every mode`() {
        assertTrue(parts(ask(dev = 30, local = true)).mayBeOnlyCopy)
        assertTrue(parts(ask(dev = 30, local = false)).mayBeOnlyCopy)
    }

    @Test fun `the cap alone in device-only mode may be the only copy`() =
        assertTrue(parts(ask(cap = true, local = true)).mayBeOnlyCopy)

    @Test fun `the cap alone outside device-only mode leaves a proven Drive copy, so no line`() =
        assertFalse(parts(ask(cap = true, local = false)).mayBeOnlyCopy)

    @Test fun `the cap together with a period still may be the only copy`() =
        assertTrue(parts(ask(dev = 30, cap = true, local = false)).mayBeOnlyCopy)

    @Test fun `the quantity is clamped into an Int`() {
        assertEquals(0, UnstarWording.clampQuantity(-5L))
        assertEquals(97, UnstarWording.clampQuantity(97L))
        assertEquals(Int.MAX_VALUE, UnstarWording.clampQuantity(Long.MAX_VALUE))
    }
}
