/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BabApps #696 (GitHub #104): a WeChat call was named "Wispr Flow is displaying over other apps". The last record of a
 * whole `dumpsys notification` ran on into the rest of the dump, where WeChat's package is mentioned again, so Android's
 * own ongoing overlay notice passed the package check. A record ends where its own indented block ends, and its package
 * is read from its header.
 *
 * The dumps are synthetic, laid out like the OP9's (Android 14): records indented 4, their fields 6, the sections after
 * the list 2 or 0.
 */
class VoipNotificationRecordsTest {

    private val wechat = "com.tencent.mm"

    private fun header(pkg: String, flagsHex: String) =
        "    NotificationRecord(0x0a11: pkg=$pkg user=UserHandle{0} id=7 tag=null importance=2 key=0|$pkg|7|null|10300: " +
            "Notification(channel=c shortcut=null contentView=null flags=0x$flagsHex color=0x00000000 vis=PRIVATE))"

    private fun record(pkg: String, flagsHex: String, title: String, text: String = "Tap for details") = listOf(
        header(pkg, flagsHex),
        "      uid=10300 userId=0",
        "      icon=Icon(typ=RESOURCE pkg=$pkg id=0x7f0800d0)",
        "      flags=0x$flagsHex",
        "      notification=",
        "          extras={",
        "            android.title=String ($title)",
        "            android.text=String ($text)",
        "          }",
        "  ",
        "      mImportance=LOW",
    ).joinToString("\n")

    /** Android's own overlay notice: ongoing (0x62), no category, no timer. */
    private val overlayNotice = record("android", "62", "Wispr Flow is displaying over other apps")

    /** What follows the list in a real dump: preferences that name the call app, and call-looking words. */
    private val trailingSections = listOf(
        "  ",
        "  mUseAttentionLight=false",
        "  mCallState=CALL_STATE_IDLE",
        "  Snoozed notifications:",
        "",
        "PackagePreferences:",
        "      AppSettings: $wechat (10300) pkg=$wechat userId=0",
        "      NotificationChannel{mId='voip', category=call flags=ONGOING_EVENT}",
        "            android.title=String (Not a caller)",
        "            android.showChronometer=Boolean (true)",
        "            android.callType=Integer (2)",
    ).joinToString("\n")

    private fun dump(vararg records: String) =
        "Current Notification Manager state:\n  Notification List:\n" + records.joinToString("\n") + "\n" + trailingSections

    @Test
    fun `another app's ongoing notice that is the last record is not the call app's caller`() {
        assertNull(VoipCallerName.extractFromDump(dump(overlayNotice), wechat))
    }

    @Test
    fun `the answer state is not read from another app's last record and the text after it`() {
        assertEquals(VoipCallerName.AnswerState.NO_NOTIFICATION, VoipCallerName.extractAnswerState(dump(overlayNotice), wechat))
    }

    @Test
    fun `the call facts are not read from another app's last record and the text after it`() {
        assertNull(VoipCallerName.extractFacts(dump(overlayNotice), wechat))
    }

    @Test
    fun `the call app's own chat notice as the last record does not borrow ongoing words from after it`() {
        // 0x10 = AUTO_CANCEL: a message, not the call. The ONGOING_EVENT further down belongs to no record.
        val chat = record(wechat, "10", "Dana", text = "see you at 5")
        assertNull(VoipCallerName.extractFromDump(dump(overlayNotice, chat), wechat))
    }

    // ---- boundaries: the call app's own record still answers (they pass on the old code by nature) ----

    @Test
    fun `the call app's own ongoing record as the last record still names the caller`() {
        val call = record(wechat, "62", "Dana", text = "Ongoing voice call")
        assertEquals("Dana", VoipCallerName.extractFromDump(dump(overlayNotice, call), wechat))
    }

    @Test
    fun `the call app's own ongoing record before another app's notice still names the caller`() {
        val call = record(wechat, "62", "Dana", text = "Ongoing voice call")
        assertEquals("Dana", VoipCallerName.extractFromDump(dump(call, overlayNotice), wechat))
    }

    @Test
    fun `a record text without any record header is still read as one record`() {
        // A ROM whose single-record output carries no header line: the old reading is kept.
        val headerless = "pkg=$wechat user=UserHandle{0}\nflags=0x62\nandroid.title=String (Dana)"
        assertEquals("Dana", VoipCallerName.extractFromDump(headerless, wechat))
    }
}
