/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class CallSwitchLines(override val text: String) : LogTemplate {
    CARRIER_UIDS("carrier uids: count={} imsfound={}"),
    ROUTE_STAY("route stays reason={} cause={}"),
    ROUTE_SWITCH("route switch: {} because {} used={}"),
    ROUTE_FAILED("route failed reason={} cause={} lost={}ms switches={}"),
    SINK_CLOSED("sink closed: {} zeroed={} held={}"),
    NEAR_TEST("near test: {} r100={} lag={}ms"),
    NEAR_TEST_UNKNOWN("near test: no answer ({})"),
    COMPOSITE_OFFSET("composite offset: near={} far={} offset={}ms drift={}ppm slotsnear={} slotsfar={}"),
    CLOCK_STEP("clock step: {}ms, conversion re-based"),
    K2_SHIFT("far shift {}ms measured={}"),
    TS_UNAVAILABLE("stream timestamp unavailable: pairing untrusted"),
    MIC_CLEARANCE("mic clearance: shipped cleared={} failed={}"),
    SOURCE_SPAN("source span: far={} near={} basis={} ms={}"),
    VERDICT_SPAN("span verdict: {} span={} side={} ms={}"),
    LEVEL_GATE("call switch not sent: {}"),
    CALL_START("call switch start: gate={} level={} voicenet={}"),
    MODE_CHANGE("audio mode: {} epoch={}"),
    PROBE_RESULT("probe: {} why={} count={}"),
    SWITCH_DONE("switch result: {} gap={}ms proof={} gate={}"),
    NEAR_DECISION("near decision: {} why={}"),
    MIC_PATH("mic path: {} why={}"),
    SINK_PRIVACY("sink privacy: {} zeroed={}ms"),
    ARM_STATE("loopback arm: {} ok={}"),
    VC_LEVELS("vc levels: {} ch0 peak={} ch1 peak={} over={}ms"),
    FAR_PLAYER("far player class: {} players={}"),
    WIFI_TRANSPORT("wifi call transport: {} why={} read={} at={}ms"),
    WIFI_TRANSPORT_NOT_READ("wifi call transport: not read (why={})"),
    WIFI_PROPS("wifi call props: {}"),
    WIFI_MIX_NOT_READY("wifi route: not switched, mix check={}"),
    SHIPPED_ROUTE("wifi route: {} reason={} mode={} incallfirst={} players={} appcalls={} bothsides={}"),
    SHIPPED_ROUTE_START("wifi route at start: {} reason={} mode={} incallfirst={} players={} appcalls={} bothsides={}"),
    SWITCH_REFUSED("switch refused: to={} result={} step={} code={}"),
    SWITCH_THREW("switch refused: to={} threw={}"),
    MIX_SWITCH_DONE("app-call mix switch: from={} reason={} exit={} discarded={}ms mix={} carrier={} callending={} failure={}"),
    MIX_SWITCH_FAILURE("{}"),
    MIX_SWITCH_NO_FAILURE("NONE"),
    PROOF_LEFT_TO_OTHER("wifi route: proven as a Wi-Fi call, but left to the new route (mix={} near={} far={})"),
    CALL_SUMMARY("call switch summary: segments={} swaps={} probes={} failures={} maxoffset={}ms shape={} verdict={} gate={}"),
    ;
    override val area get() = "CALLSWITCH"
}
