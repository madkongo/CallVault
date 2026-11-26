package com.baba.callvault.system.storage

import com.baba.callvault.system.storage.UnstarWording.Where
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #426: which constraint parts and which place the dialog names, from settings only. */
class UnstarWordingTest {
    private fun ask(dev: Int = 0, drv: Int = 0, cap: Boolean = false, age: Long = 90) =
        UnstarRisk.Verdict(UnstarRisk.Kind.ASK, dev, drv, cap, age)

    private fun parts(v: UnstarRisk.Verdict) = UnstarWording.of(v)

    @Test fun `device period only is this phone`() =
        assertEquals(UnstarWording.Parts(30, 0, false, Where.PHONE, 90), parts(ask(dev = 30)))

    @Test fun `Drive period only is Google Drive`() =
        assertEquals(UnstarWording.Parts(0, 60, false, Where.DRIVE, 90), parts(ask(drv = 60)))

    @Test fun `cap only is this phone`() =
        assertEquals(UnstarWording.Parts(0, 0, true, Where.PHONE, 90), parts(ask(cap = true)))

    @Test fun `device and Drive is both`() = assertEquals(Where.BOTH, parts(ask(dev = 30, drv = 60)).where)

    @Test fun `device and cap is this phone`() = assertEquals(Where.PHONE, parts(ask(dev = 30, cap = true)).where)

    @Test fun `Drive and cap is both`() = assertEquals(Where.BOTH, parts(ask(drv = 60, cap = true)).where)

    @Test fun `all three is both`() =
        assertEquals(UnstarWording.Parts(30, 60, true, Where.BOTH, 90), parts(ask(dev = 30, drv = 60, cap = true)))
}
