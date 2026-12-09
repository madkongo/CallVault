/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class TrustLines(override val text: String) : LogTemplate {
    TW_RUN("TW_RUN trigger={}"),
    TW_GATE("TW_GATE {}"),
    TW_SNAPSHOT("TW_SNAPSHOT trusted={} served={} wd={} reconnectMode={} apiShape={} entries={} siblings={} savedNearby={} nearby={}"),
    TW_ALLOW("TW_ALLOW step={} n={} verified={} dropped-current={}"),
    TW_ALLOW_SKIPPED("TW_ALLOW step={} skipped {} n={}"),
    TW_OUTCOME("TW_OUTCOME {} key={} kept-for-leave={}"),
    TW_OUTCOME_NO_ID("TW_OUTCOME {}"),
    TW_LIST_FULL("TW_LIST_FULL entries={}: no more neighbours added this boot; the current network still is"),
    TW_LEAVE("TW_LEAVE n={} verified={} dropped-current={}"),
    TW_LEAVE_SKIPPED("TW_LEAVE skipped {} n={}"),
    TW_QUIRK("TW_QUIRK_WD_KEPT_OFF_WIFI: Wireless debugging reads on with no Wi-Fi on two ticks {} s apart; reconnect behaviour assumed for this boot"),
    TW_TOGGLE("TW_TOGGLE phase={} guard={}"),
    TW_DISABLE_NOT_PROVEN("DISABLE_NOT_PROVEN ms={} verdict={}: the trust was not added; the switch is put back as before"),
    TW_SYNC("TW_SYNC {} trusted={}"),
    TW_HIDDEN_SERVER("TW_SYNC HIDDEN_SERVER: Android still serves Wireless debugging with the switch at 0 after the 1-then-0; key-gated; later joins this boot defer the current network to the leave"),
    TW_RECOVERY_WAIT("RECOVERY_WAIT ms={}: the recorder is not answering; the trust is added before the switch is put back"),
    TW_RECOVERY_TRUST("RECOVERY_TRUST {}"),
    TW_RECOVERY_PROMPT("RECOVERY_PROMPT {}: Wireless debugging is written back on without the trust; Android may ask, and CallVault's notice offers Allow this Wi-Fi"),
    TW_RECOVERY_SYNC("RECOVERY_SYNC restoreTo=0 wrote={} served={}"),
    TW_HEADER("Trusted Wi-Fi: setting={} ({}), reconnect mode={}, approved by CallVault={}, last run={} {} s ago"),
    TW_HEADER_NEVER("Trusted Wi-Fi: setting={} ({}), reconnect mode={}, approved by CallVault={}, last run=none"),
    OUTAGE_NOTICE("OUTAGE_NOTICE {} seen={} possible={}"),
    VOIP_NR_EVIDENCE("VOIP_NR_EVIDENCE {} samples={} consecutive={} maxGap={} ms"),
    ;
    override val area get() = "TRUST"
}
