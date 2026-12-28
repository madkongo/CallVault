/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Missing binder delivery cannot distinguish a stopped server from a frozen one. */
class ShizukuWordingTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private val unavailable = mapOf(
        "values" to "Shizuku was unavailable",
        "values-ar" to "لم يكن Shizuku متاحًا",
        "values-b+zh+Hant" to "Shizuku 當時無法使用",
        "values-bn" to "Shizuku উপলব্ধ ছিল না",
        "values-de" to "Shizuku war nicht verfügbar",
        "values-el" to "το Shizuku δεν ήταν διαθέσιμο",
        "values-es" to "Shizuku no estaba disponible",
        "values-fa" to "Shizuku در دسترس نبود",
        "values-fr" to "Shizuku était indisponible",
        "values-hu" to "a Shizuku nem volt elérhető",
        "values-it" to "Shizuku non era disponibile",
        "values-pl" to "Shizuku było niedostępne",
        "values-pt-rBR" to "o Shizuku não estava disponível",
        "values-ru" to "Shizuku был недоступен",
        "values-tr" to "Shizuku kullanılamıyordu",
        "values-uk" to "Shizuku був недоступний",
        "values-vi" to "Shizuku không khả dụng",
        "values-zh-rCN" to "Shizuku 当时无法使用",
    )

    private fun strings(folder: File): Map<String, String> {
        val entry = Regex("""<string name="([^"]+)">(.*?)</string>""")
        return listOf("strings.xml", "strings_g05a.xml", "strings_g505.xml").flatMap { file ->
            entry.findAll(File(folder, file).readText()).map { it.groupValues[1] to it.groupValues[2] }
        }.toMap()
    }

    // Both surfaces can appear even when there is no Shizuku app to open.
    @Test
    fun sharedGuidancePointsToCallVaultSettingsInEveryLocale() {
        val guidance = mapOf(
            "values" to "Check CallVault Settings for Shizuku instructions.",
            "values-ar" to "راجع إعدادات CallVault للاطّلاع على تعليمات Shizuku.",
            "values-b+zh+Hant" to "請前往 CallVault 設定查看 Shizuku 操作說明。",
            "values-bn" to "Shizuku সংক্রান্ত নির্দেশনার জন্য CallVault-এর সেটিংস দেখুন।",
            "values-de" to "Hinweise zu Shizuku finden Sie in den CallVault-Einstellungen.",
            "values-el" to "Για οδηγίες σχετικά με το Shizuku, δείτε τις ρυθμίσεις του CallVault.",
            "values-es" to "Consulta las instrucciones de Shizuku en los ajustes de CallVault.",
            "values-fa" to "برای راهنمایی دربارهٔ Shizuku به تنظیمات CallVault مراجعه کنید.",
            "values-fr" to "Consultez les instructions pour Shizuku dans les paramètres de CallVault.",
            "values-hu" to "A Shizuku útmutatóját a CallVault beállításaiban találja.",
            "values-it" to "Per le istruzioni su Shizuku, consulta le impostazioni di CallVault.",
            "values-pl" to "Instrukcje dotyczące Shizuku znajdziesz w ustawieniach CallVault.",
            "values-pt-rBR" to "Consulte as instruções sobre o Shizuku nas configurações do CallVault.",
            "values-ru" to "Инструкции по Shizuku см. в настройках CallVault.",
            "values-tr" to "Shizuku ile ilgili talimatlar için CallVault ayarlarına bakın.",
            "values-uk" to "Інструкції щодо Shizuku дивіться в налаштуваннях CallVault.",
            "values-vi" to "Xem hướng dẫn về Shizuku trong phần cài đặt của CallVault.",
            "values-zh-rCN" to "请前往 CallVault 设置查看 Shizuku 操作说明。",
        )
        assertEquals(unavailable.keys, guidance.keys)
        for ((folder, suggestion) in guidance) {
            val text = strings(File(res, folder))
            val title = text.getValue("home_status_shizuku_title")
            val separator = when (folder) {
                "values-b+zh+Hant", "values-zh-rCN" -> "。"
                "values-bn" -> "। "
                else -> ". "
            }
            assertEquals(folder, suggestion, text.getValue("home_status_shizuku_suggestion"))
            assertEquals(folder, title + separator + suggestion, text.getValue("notif_health_recorder_text_shizuku"))
        }
    }

    @Test
    fun missingBinderUsesReadinessAndCheckActionInEveryLocale() {
        val shipped = res.listFiles()!!.filter { it.name.startsWith("values") && File(it, "strings.xml").isFile }
        assertEquals(unavailable.keys, shipped.map { it.name }.toSet())
        for (folder in shipped) {
            val text = strings(folder)
            val title = text.getValue("home_status_shizuku_title")
            val settings = text.getValue("settings_shizuku_not_running")
            val check = settings.removePrefix(title).trimStart('.', ' ', '。', '।')
            assertTrue(folder.name, settings.startsWith(title) && "Shizuku" in check)
            if (folder.name == "values") {
                assertEquals("Shizuku is not ready", title)
                assertEquals("Open Shizuku and check its status.", check)
            }
            for (key in listOf("permissions_shizuku_offer_title_stopped", "home_hero_pill_shizuku", "mode_switch_cause_not_ready")) {
                assertEquals("$folder/$key", title, text.getValue(key))
            }
            val switch = text.getValue("mode_switch_shizuku_not_running")
            assertTrue(folder.name, switch.startsWith(title) && check in switch)
            assertTrue(folder.name, check in text.getValue("permissions_shizuku_offer_stopped"))
            val distinct = listOf("settings_shizuku_not_running", "settings_shizuku_no_permission",
                "settings_shizuku_not_installed", "g505_shizuku_not_answering")
            assertEquals(folder.name, distinct.size, distinct.map { text.getValue(it) }.toSet().size)
        }
    }

    @Test
    fun missedCallDescribesPastAvailabilityWithOrWithoutCaller() {
        for ((folder, reason) in unavailable) {
            val text = strings(File(res, folder))
            val named = text.getValue("home_health_missed_shizuku")
            val unnamed = text.getValue("home_health_missed_shizuku_unnamed")
            assertTrue(folder, named.endsWith(reason) && unnamed.endsWith(reason))
            assertTrue(folder, "%1\$s" in named && "%" !in unnamed)
        }
    }
}
