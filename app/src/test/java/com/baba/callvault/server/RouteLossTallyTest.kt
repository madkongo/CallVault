/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #422, measure first: a new loss near a route change is put down to it, any other is not; no route change says nothing. */
class RouteLossTallyTest {

    @Test fun `a capture whose route never changed has no route changes to report whatever it lost`() {
        val t = RouteLossTally()
        t.noteNewLoss(10_000)
        assertEquals(0, t.routeChanges); assertEquals(1, t.elsewhere)
    }

    @Test fun `a loss within a second after a route change counts on the route and a later one does not`() {
        val t = RouteLossTally()
        t.noteRouteChange(5_000)
        t.noteNewLoss(5_400)
        t.noteNewLoss(9_000)
        assertEquals(1, t.routeChanges); assertEquals(1, t.onRoute); assertEquals(1, t.elsewhere)
    }

    @Test fun `a loss before the first route change is not put down to it`() {
        val t = RouteLossTally()
        t.noteNewLoss(1_000)
        t.noteRouteChange(2_000)
        assertEquals(1, t.routeChanges); assertEquals(0, t.onRoute); assertEquals(1, t.elsewhere)
    }

    @Test fun `every route change is counted`() {
        val t = RouteLossTally()
        repeat(6) { t.noteRouteChange(1_000L * it) }
        assertEquals(6, t.routeChanges)
    }
}
