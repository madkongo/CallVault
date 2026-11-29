package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Security L9 (BabApps #442, kept at #484 F-end): no network, device or host identifier in ANY log call, the debug log included.
 * The value scanner, its derived forwarders, the allowlist and the measurement scan of G-4 and G12-B are retired: an always-on
 * line is a SafeLine now, which holds only typed arguments, so what the scanner proved by reading text is proven by the type.
 */
class AlwaysOnLogScanGuardTest {

    private companion object {
        /**
         * The always-on sinks. `journal(` and `timeline(` are local wrappers (every one in the app forwards to
         * DriveCopyJournal, TransportTimeline or UsbDebuggingEvents); a declaration (`fun journal(`) carries no template.
         */
        const val ALWAYS_ON_SINKS =
            """CallEndLog\.(?:record|decision)|CallDecisionJournal\.record|alwaysOnFile\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|DriveCopyJournal\.record|(?<![.\w])(?:journal|timeline)"""
        val interpolation = Regex("""\$\{([^}]*)\}|\$([A-Za-z_]\w*)""")

        /** Every template interpolation reaching a sink matched by [sink], with its offset: direct, or through a local val. */
        fun interpolations(src: String, sink: Regex): Pair<Cleaned, List<Pair<Int, String>>> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            val out = mutableListOf<Pair<Int, String>>()
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                for ((at, text) in templates(cl, fns, open, close)) {
                    for (i in interpolation.findAll(text)) out += (at + i.range.first) to i.groupValues[1].ifEmpty { i.groupValues[2] }
                }
            }
            return cl to out
        }

        /** The call's own arguments, plus a line built in a local val and passed by name (same function). */
        fun templates(cl: Cleaned, fns: List<Fn>, open: Int, close: Int): List<Pair<Int, String>> =
            listOf(open to cl.code.substring(open, close)) + GuardKit.localTemplates(cl, fns, open, cl.masked.substring(open, close))
    }

    /** Security L9: any log call, AppLogger (the debug log, the recorder's ring) included. */
    object IdentifierScanner {
        private val sink = Regex("""\b(?:AppLogger\.[vdiwe]|$ALWAYS_ON_SINKS)\s*\(""")
        // Round 4 (S-L3): host, ip, serial, mac and email too.
        private val identifier = Regex("""(?i)ssid|bssid|\.mac\b|\bmac\b|macaddr|devicename|hostname|\bhost\b|\bip\b|ipaddress|\bserial\b|email|btname|alias""")

        fun scan(src: String): List<Hit> {
            val (cl, found) = interpolations(src, sink)
            // A host through TraceText.scrubHosts is its typed form (`<ip:private>`), never the address.
            return found.filter { (_, expr) -> !expr.contains("SaltedKey.render(") && !expr.contains("scrubHosts") && identifier.containsMatchIn(expr) }
                .map { cl.hit(it.first) }.distinctBy { it.line to it.text }
        }
    }

    @Test
    fun noNetworkOrDeviceIdentifierInAnyLogLine() = GuardKit.ratchet(
        "AlwaysOnLogIdentifiers",
        "G12-B L9: a log line (AppLogger or an always-on sink) interpolates an SSID, BSSID, MAC, device, host or Bluetooth name, or an alias.",
        GuardKit.mainSources().associate { (p, s) -> p to IdentifierScanner.scan(s) },
        "Fix: log what happened to the network or device (approved, connected, a count), never its name or address.",
    )

    /** Design §9 SsidNeverLoggedTest's scan sample: an SSID in a recorder AppLogger line trips the scan. */
    @Test
    fun identifierScanTripsOnAnSsidInAnyLogCall() {
        assertEquals(1, IdentifierScanner.scan("""AppLogger.i(TAG, "x ${'$'}{identity.ssid}")""").size)
        assertEquals(1, IdentifierScanner.scan("""AppLogger.d(TAG, "bt ${'$'}btName")""").size)
        assertEquals(1, IdentifierScanner.scan("""TransportTimeline.event(ctx, "host ${'$'}{info.hostName}")""").size)
        assertEquals(1, IdentifierScanner.scan("""journal("ap ${'$'}{wifi.bssid}")""").size)
        assertEquals(0, IdentifierScanner.scan("""AppLogger.i(TAG, "approved (alwaysAllow=${'$'}alwaysAllow)")""").size)
        assertEquals(0, IdentifierScanner.scan("""AppLogger.i(TAG, "key ${'$'}{SaltedKey.render(bssid, salt)}")""").size)
    }
}
