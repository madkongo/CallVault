/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import java.text.DateFormatSymbols
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingCardTimeTest {
    @Test fun dateAndPreferredTimeAtEveryAge() {
        val today = LocalDate.now()
        val dates = listOf(0L, 1L, 2L, 3L, 4L, 30L).map { today.minusDays(it) } + today.minusYears(1)
        val app = RuntimeEnvironment.getApplication()
        val key = Settings.System.TIME_12_24
        val original = Settings.System.getString(app.contentResolver, key)
        try {
            for (locale in listOf(Locale.forLanguageTag("ru-RU"), Locale.US)) {
                val config = Configuration(app.resources.configuration).apply { setLocale(locale) }
                val context = app.createConfigurationContext(config)
                for (clock in listOf("12", "24")) {
                    Settings.System.putString(app.contentResolver, key, clock)
                    dates.forEach { date ->
                        checkLabel(context, locale, clock, date, 9)
                        checkLabel(context, locale, clock, date, 21)
                    }
                }
            }
        } finally {
            Settings.System.putString(app.contentResolver, key, original)
        }
    }

    private fun checkLabel(context: Context, locale: Locale, clock: String, date: LocalDate, hour: Int) {
        val millis = date.atTime(hour, 7).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val label = RecordingCardLogic.compactWhen(context, millis)
        println("Card sample $locale $clock $date $hour -> $label")
        val datePattern = if (locale == Locale.US) "M/d/yyyy" else "dd.MM.yyyy"
        assertTrue(label, label.contains(date.format(DateTimeFormatter.ofPattern(datePattern, locale))))
        val time = if (clock == "24") "%02d:07".format(Locale.US, hour) else "9:07"
        assertTrue(label, Regex("(?<![0-9])$time(?![0-9])").containsMatchIn(label))
        val periods = DateFormatSymbols(locale).amPmStrings
        if (clock == "12") assertTrue(label, label.contains(periods[hour / 12]))
        else assertTrue(label, periods.none { label.contains(it) })
    }
}
