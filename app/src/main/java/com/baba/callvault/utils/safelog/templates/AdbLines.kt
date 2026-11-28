/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class AdbLines(override val text: String) : LogTemplate {
    EVENT("event: {}"),
    FAILURE_CAUSE("{}"),
    FAILURE_CAUSE_NONE("returned false (no exception)"),
    READ_BACK("adb_wifi_enabled read-back={}"),
    READ_BACK_UNREADABLE("adb_wifi_enabled read-back=unreadable"),
    ADBD_DESCRIBED("{}(raw={})"),
    SYSTEM_PROPERTY("{}"),
    UNREADABLE("(unreadable)"),
    WORD_EMPTY(""),
    WORD_ON("on"),
    WORD_OFF("off"),
    WORD_ON_CAPS("ON"),
    WORD_ALIVE("alive"),
    WORD_DOWN("DOWN"),
    WORD_ARMED("armed"),
    WORD_NONE("none"),
    WORD_EXEMPT("exempt"),
    WORD_YES("YES"),
    WORD_NO("no"),
    WORD_RESTRICTED("RESTRICTED"),
    WORD_OK("ok"),
    WORD_ABSENT("absent"),
    WORD_QUESTION("?"),
    WORD_OTHER("<other>"),
    SHELL_ON_R1("on(r1)"),
    SHELL_SKIP("skip"),
    SHELL_NO_RECORDER("?(no recorder)"),
    SHELL_FAILED("?(failed)"),
    SHELL_SWITCH_CHANGED("?(switch changed)"),
    SHELL_DROPPED("?(dropped: switch changed mid-read)"),
    SHELL_STALE("?(stale)"),
    USB_STATE_CONNECTED("connected"),
    USB_STATE_CONFIGURED("configured"),
    USB_STATE_HOST_CONNECTED("host_connected"),
    USB_STATE_UNLOCKED("unlocked"),
    USB_POWER_BATTERY("battery"),
    USB_POWER_AC("ac"),
    USB_POWER_USB("usb"),
    USB_POWER_WIRELESS("wireless"),
    USB_OFF_SNAPSHOT("screen={} locked={} power={} usb=[{}] wifi={} allow_charging_adb={}"),
    TIMELINE_STATE("recorder={} adbd={} usb={}(shell:{}) wd={} wifi={} offlinePort={}{} chargeOnlyAdb={} batterySaver={} batteryOpt={} bgRestricted={} bucket={} sys.usb.config={} sys.usb.state={}"),
    TIMELINE_SCREEN(" screen={}{}"),
    TIMELINE_LOCKED("+locked"),
    TIMELINE_SNAPSHOT("state ({}): {}"),
    SNAPSHOT_WHY_TICK("tick"),
    SNAPSHOT_WHY_SCREEN("screen"),
    SNAPSHOT_WHY_DEATH("death"),
    SNAPSHOT_WHY_RELAUNCH("relaunch"),
    DEATH_LINE("{}: init.svc.adbd={} sys.usb.config={} sys.usb.state={}"),
    DEATH_LABEL_DIED("recorder died"),
    DEATH_LABEL_FIRST_SEEN("recorder down (first seen by the keep-alive tick)"),
    ;
    override val area get() = "ADB"
}
