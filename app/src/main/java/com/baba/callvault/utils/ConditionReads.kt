/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Intent
import android.net.NetworkCapabilities
import android.os.BatteryManager

/** The sticky `BATTERY_CHANGED` as the table reads it. [batteryLow] null: the intent has no `EXTRA_BATTERY_LOW`. */
data class BatteryReading(val plugged: Int, val status: Int, val batteryLow: Boolean?, val level: Int, val scale: Int) {

    /**
     * Plugged in, or charging or full. Deliberately not WorkManager's status-only rule: a phone with a charge limit reports
     * NOT_CHARGING while plugged in, and must not be stopped for it (r2 §3.2).
     */
    val isCharging: Boolean
        get() = plugged != 0 || status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

    /** `!EXTRA_BATTERY_LOW` when the intent has it (API 28+); otherwise WorkManager's own rule (BatteryNotLowTracker). */
    val isNotLow: Boolean
        get() = batteryLow?.not()
            ?: (status == BatteryManager.BATTERY_STATUS_UNKNOWN || level.toFloat() / scale > ConditionReads.LOW_FRACTION)
}

/** What one read of the world returned. A null field was unreadable (the read threw, or the sticky intent was null). */
data class SourceRead(
    val battery: BatteryReading? = null,
    val platformCharging: Boolean? = null,
    val platformCapacity: Int? = null,
    val storageNotLow: Boolean? = null,
    val net: NetRead? = null,
)

/** A read turned into the state machine's event, and the needs that could not be read (each told once per run). */
data class ReadResult(val event: ConditionEvent.Read, val unread: Set<ConditionNeed>)

/**
 * The initial-state column of the per-need table (BabApps #597, design r2 §3.2): the Android values as the table reads them, and
 * what a run assumes when a value cannot be read.
 */
object ConditionReads {

    /** WorkManager's battery-low threshold (level / scale). */
    const val LOW_FRACTION = 0.15f

    /** A platform capacity above this is not low (r2 §3.2: 16 is not low, 15 is). */
    const val LOW_CAPACITY_PERCENT = 15

    /** A trigger that fired this recently found the conditions met (r2 §3.2 unreadable battery, step 2). */
    const val FIRED_RECENT_MS = 60_000L

    /**
     * A battery or storage broadcast, mapped to its need; null for an action that says nothing. `ACTION_DISCHARGING` is one of those
     * on purpose: while plugged in it is a charge limit or a thermal pause, not "off the charger" (r2 §3.2).
     */
    @Suppress("DEPRECATION") // DEVICE_STORAGE_LOW/OK: deprecated, still sticky and delivered to dynamic receivers (r2 §8.2)
    fun fromAction(action: String?): ConditionEvent.Broadcast? = when (action) {
        Intent.ACTION_POWER_CONNECTED, BatteryManager.ACTION_CHARGING -> ConditionEvent.Broadcast(ConditionNeed.CHARGING, true)
        Intent.ACTION_POWER_DISCONNECTED -> ConditionEvent.Broadcast(ConditionNeed.CHARGING, false)
        Intent.ACTION_BATTERY_OKAY -> ConditionEvent.Broadcast(ConditionNeed.BATTERY_NOT_LOW, true)
        Intent.ACTION_BATTERY_LOW -> ConditionEvent.Broadcast(ConditionNeed.BATTERY_NOT_LOW, false)
        Intent.ACTION_DEVICE_STORAGE_OK -> ConditionEvent.Broadcast(ConditionNeed.STORAGE_NOT_LOW, true)
        Intent.ACTION_DEVICE_STORAGE_LOW -> ConditionEvent.Broadcast(ConditionNeed.STORAGE_NOT_LOW, false)
        else -> null
    }

    /** The actions a receiver for [needs] listens to. */
    @Suppress("DEPRECATION")
    fun actionsFor(needs: RunNeeds): List<String> = buildList {
        if (ConditionNeed.CHARGING in needs.needs) addAll(listOf(Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED, BatteryManager.ACTION_CHARGING))
        if (ConditionNeed.BATTERY_NOT_LOW in needs.needs) addAll(listOf(Intent.ACTION_BATTERY_OKAY, Intent.ACTION_BATTERY_LOW))
        if (ConditionNeed.STORAGE_NOT_LOW in needs.needs) addAll(listOf(Intent.ACTION_DEVICE_STORAGE_OK, Intent.ACTION_DEVICE_STORAGE_LOW))
    }

    fun battery(intent: Intent): BatteryReading = BatteryReading(
        plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
        status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1),
        batteryLow = if (intent.hasExtra(BatteryManager.EXTRA_BATTERY_LOW)) intent.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false) else null,
        level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
        scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
    )

    /** The sticky `DEVICE_STORAGE_LOW/OK`: none, or OK, is not low. */
    @Suppress("DEPRECATION")
    fun storageNotLow(sticky: Intent?): Boolean = sticky?.action != Intent.ACTION_DEVICE_STORAGE_LOW

    fun netCaps(caps: NetworkCapabilities): NetCaps = NetCaps(
        internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        notRoaming = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
    )

    /**
     * [read] as an event for [needs]. A null sticky battery takes the platform read, then (at the start read only) the trigger's
     * fire time: fired less than [FIRED_RECENT_MS] ago is met, older or absent is unmet. A re-read that is still unreadable leaves
     * the value as it was. Storage and network reads that threw count as met. Every unreadable need is in [ReadResult.unread].
     */
    fun toEvent(needs: RunNeeds, read: SourceRead, firedAtWall: Long?, nowWall: Long, isStart: Boolean): ReadResult {
        val firedRecently = firedAtWall != null && nowWall - firedAtWall in 0 until FIRED_RECENT_MS
        val fallback = if (isStart) firedRecently else null
        val capacityNotLow = read.platformCapacity?.takeIf { it != Int.MIN_VALUE && it != 0 }?.let { it > LOW_CAPACITY_PERCENT }
        val values = mapOf(
            ConditionNeed.CHARGING to (read.battery?.isCharging ?: read.platformCharging ?: fallback),
            ConditionNeed.BATTERY_NOT_LOW to (read.battery?.isNotLow ?: capacityNotLow ?: fallback),
            ConditionNeed.STORAGE_NOT_LOW to (read.storageNotLow ?: true),
        ).filterKeys { it in needs.needs }
        val unread = buildSet {
            if (read.battery == null) addAll(values.keys.filter { it == ConditionNeed.CHARGING || it == ConditionNeed.BATTERY_NOT_LOW })
            if (read.storageNotLow == null && ConditionNeed.STORAGE_NOT_LOW in values) add(ConditionNeed.STORAGE_NOT_LOW)
            if (read.net == NetRead.Unreadable) needs.network?.let(::add)
        }
        val met = values.mapNotNull { (need, value) -> value?.let { need to it } }.toMap()
        return ReadResult(ConditionEvent.Read(met, read.net?.takeIf { needs.network != null }), unread)
    }
}
