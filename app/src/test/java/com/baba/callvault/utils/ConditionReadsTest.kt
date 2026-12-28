/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Intent
import android.os.BatteryManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #597 commit 1: the per-need table's reads (design r2 §3.2, tests T12 and T26). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConditionReadsTest {

    private fun batteryIntent(plugged: Int, status: Int, level: Int = 50, scale: Int = 100, low: Boolean? = null) =
        Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
            putExtra(BatteryManager.EXTRA_STATUS, status)
            putExtra(BatteryManager.EXTRA_LEVEL, level)
            putExtra(BatteryManager.EXTRA_SCALE, scale)
            low?.let { putExtra(BatteryManager.EXTRA_BATTERY_LOW, it) }
        }

    private val battery = RunNeeds(setOf(ConditionNeed.CHARGING, ConditionNeed.BATTERY_NOT_LOW))

    @Test
    fun `plugged in and NOT_CHARGING is charging, unplugged and discharging is not`() {
        // A phone with a charge limit: plugged in, status NOT_CHARGING.
        assertTrue(ConditionReads.battery(batteryIntent(BatteryManager.BATTERY_PLUGGED_AC, BatteryManager.BATTERY_STATUS_NOT_CHARGING)).isCharging)
        assertTrue(ConditionReads.battery(batteryIntent(0, BatteryManager.BATTERY_STATUS_FULL)).isCharging)
        assertFalse(ConditionReads.battery(batteryIntent(0, BatteryManager.BATTERY_STATUS_DISCHARGING)).isCharging)
    }

    @Test
    fun `POWER_DISCONNECTED is the only loss of charging, DISCHARGING while plugged in is none`() {
        assertNull("a charge limit or a thermal pause, not off the charger", ConditionReads.fromAction(BatteryManager.ACTION_DISCHARGING))
        assertEquals(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false), ConditionReads.fromAction(Intent.ACTION_POWER_DISCONNECTED))
        assertEquals(ConditionEvent.Broadcast(ConditionNeed.CHARGING, true), ConditionReads.fromAction(Intent.ACTION_POWER_CONNECTED))
        assertEquals(ConditionEvent.Broadcast(ConditionNeed.CHARGING, true), ConditionReads.fromAction(BatteryManager.ACTION_CHARGING))
        assertEquals(ConditionEvent.Broadcast(ConditionNeed.BATTERY_NOT_LOW, false), ConditionReads.fromAction(Intent.ACTION_BATTERY_LOW))
        assertEquals(ConditionEvent.Broadcast(ConditionNeed.BATTERY_NOT_LOW, true), ConditionReads.fromAction(Intent.ACTION_BATTERY_OKAY))
        @Suppress("DEPRECATION")
        assertEquals(ConditionEvent.Broadcast(ConditionNeed.STORAGE_NOT_LOW, false), ConditionReads.fromAction(Intent.ACTION_DEVICE_STORAGE_LOW))
    }

    @Test
    fun `battery not low at the start is WorkManager's level rule from 15 to 20 percent, whatever EXTRA_BATTERY_LOW says`() {
        val discharging = BatteryManager.BATTERY_STATUS_DISCHARGING
        // A ROM that warns at 20 %: the low flag is set at 16 to 20 %, where WorkManager (level/scale > 0.15) released the run.
        for (level in 16..20) assertTrue("$level %", ConditionReads.battery(batteryIntent(0, discharging, level = level, low = true)).isNotLow)
        // 15 % is low for WorkManager, whatever the flag says; and so with no flag.
        assertFalse(ConditionReads.battery(batteryIntent(0, discharging, level = 15, low = false)).isNotLow)
        assertFalse(ConditionReads.battery(batteryIntent(0, discharging, level = 15)).isNotLow)
        // WorkManager's UNKNOWN status is not low.
        assertTrue(ConditionReads.battery(batteryIntent(0, BatteryManager.BATTERY_STATUS_UNKNOWN, level = 5)).isNotLow)
    }

    @Test
    fun `a run started at 18 percent with the low flag set is stopped by a BATTERY_LOW broadcast after the start`() {
        val notLow = RunNeeds(setOf(ConditionNeed.BATTERY_NOT_LOW))
        val reading = ConditionReads.battery(batteryIntent(0, BatteryManager.BATTERY_STATUS_DISCHARGING, level = 18, low = true))
        val read = ConditionReads.toEvent(notLow, SourceRead(battery = reading), null, 0L, isStart = true).event
        var s = RunConditions.reduce(RunConditions.initial(notLow), read, 0L)
        assertNull("WorkManager released it, so it starts", RunConditions.unmetAtStart(s))
        s = RunConditions.reduce(s, ConditionEvent.Arm, 0L)
        s = RunConditions.reduce(s, checkNotNull(ConditionReads.fromAction(Intent.ACTION_BATTERY_LOW)), 10L)
        assertEquals(ConditionNeed.BATTERY_NOT_LOW, s.lost)
    }

    @Test
    fun `a null battery intent is decided by the platform read before the fire time`() {
        val now = 1_000_000L
        val recent = now - 10_000L
        val read = ConditionReads.toEvent(battery, SourceRead(platformCharging = false, platformCapacity = 15), recent, now, isStart = true)
        assertEquals(mapOf(ConditionNeed.CHARGING to false, ConditionNeed.BATTERY_NOT_LOW to false), read.event.met)
        assertEquals("both told once as unread", battery.needs, read.unread)
        val sixteen = ConditionReads.toEvent(battery, SourceRead(platformCharging = true, platformCapacity = 16), null, now, isStart = true)
        assertEquals(mapOf(ConditionNeed.CHARGING to true, ConditionNeed.BATTERY_NOT_LOW to true), sixteen.event.met)
    }

    @Test
    fun `an unreadable battery is met only within 60 s of the trigger firing, and a re-read that is still unreadable keeps the value`() {
        val now = 1_000_000L
        val unreadable = SourceRead(platformCapacity = Int.MIN_VALUE)
        val old = ConditionReads.toEvent(battery, unreadable, now - 61_000L, now, isStart = true)
        assertEquals(mapOf(ConditionNeed.CHARGING to false, ConditionNeed.BATTERY_NOT_LOW to false), old.event.met)
        val absent = ConditionReads.toEvent(battery, SourceRead(platformCapacity = 0), null, now, isStart = true)
        assertEquals(mapOf(ConditionNeed.CHARGING to false, ConditionNeed.BATTERY_NOT_LOW to false), absent.event.met)
        val fresh = ConditionReads.toEvent(battery, unreadable, now - 10_000L, now, isStart = true)
        assertEquals(mapOf(ConditionNeed.CHARGING to true, ConditionNeed.BATTERY_NOT_LOW to true), fresh.event.met)
        val reread = ConditionReads.toEvent(battery, unreadable, now - 10_000L, now, isStart = false)
        assertEquals("a re-read never uses the fire time", emptyMap<ConditionNeed, Boolean>(), reread.event.met)
        assertEquals(battery.needs, reread.unread)
    }

    @Test
    fun `storage and network reads that threw count as met and are told, a low storage sticky is not met`() {
        val needs = RunNeeds(setOf(ConditionNeed.STORAGE_NOT_LOW, ConditionNeed.CONNECTED))
        val threw = ConditionReads.toEvent(needs, SourceRead(storageNotLow = null, net = NetRead.Unreadable), null, 0L, isStart = true)
        assertEquals(mapOf(ConditionNeed.STORAGE_NOT_LOW to true), threw.event.met)
        assertEquals(NetRead.Unreadable, threw.event.net)
        assertEquals(needs.needs, threw.unread)
        @Suppress("DEPRECATION")
        assertFalse(ConditionReads.storageNotLow(Intent(Intent.ACTION_DEVICE_STORAGE_LOW)))
        @Suppress("DEPRECATION")
        assertTrue(ConditionReads.storageNotLow(Intent(Intent.ACTION_DEVICE_STORAGE_OK)))
        assertTrue(ConditionReads.storageNotLow(null))
    }
}
