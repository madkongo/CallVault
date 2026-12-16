/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class UserStopNoticeCopyTest {
    // Reopening proves neither that calls were missed nor that recording is now available.
    // Pin the complete warning so a promise appended to the status hint also fails.
    @Test
    fun everyLocaleWarnsOfPossibleGapsAndPointsToHome() {
        val res = File("src/main/res")
        val locales = res.listFiles()!!.filter { File(it, "strings.xml").isFile }
        assertEquals(warnings.keys, locales.map { it.name }.toSet())
        val body = Regex("""<string name="notif_stopped_by_user_text">([^<]+)</string>""")
        for (locale in locales) {
            val xml = File(locale, "strings_notifications.xml").readText()
            assertEquals(locale.name, warnings.getValue(locale.name), body.find(xml)?.groupValues?.get(1))
        }
    }

    private val warnings = mapOf(
        "values" to "CallVault is open again. Calls may have gone unrecorded while it was stopped. Check recording status on the home screen.",
        "values-ar" to "فُتح CallVault مجددًا. ربما لم تُسجّل بعض المكالمات أثناء توقفه. تحقّق من حالة التسجيل على الشاشة الرئيسية.",
        "values-b+zh+Hant" to "CallVault 已重新開啟。停止期間的通話可能未錄音。請在主畫面查看錄音狀態。",
        "values-bn" to "CallVault আবার খোলা হয়েছে। বন্ধ থাকার সময় কিছু কল রেকর্ড না হয়ে থাকতে পারে। হোম স্ক্রিনে রেকর্ডিংয়ের স্ট্যাটাস দেখুন।",
        "values-de" to "CallVault ist wieder geöffnet. Während des Stopps wurden Anrufe eventuell nicht aufgezeichnet. Prüfe den Aufnahmestatus auf dem Startbildschirm.",
        "values-el" to "Το CallVault άνοιξε ξανά. Όσο ήταν κλειστό, ίσως δεν καταγράφηκαν κάποιες κλήσεις. Ελέγξτε την κατάσταση εγγραφής στην αρχική οθόνη.",
        "values-es" to "CallVault se ha vuelto a abrir. Es posible que no se grabaran llamadas mientras estaba detenido. Consulta el estado de la grabación en la pantalla de inicio.",
        "values-fa" to "CallVault دوباره باز شد. ممکن است هنگام توقف برنامه برخی تماس‌ها ضبط نشده باشند. وضعیت ضبط را در صفحه اصلی بررسی کنید.",
        "values-fr" to "CallVault est de nouveau ouvert. Certains appels ont pu ne pas être enregistrés pendant l’arrêt. Vérifiez l’état de l’enregistrement sur l’écran d’accueil.",
        "values-hu" to "A CallVault újra megnyílt. Amíg le volt állítva, egyes hívások rögzítése elmaradhatott. Ellenőrizd a rögzítés állapotát a kezdőképernyőn.",
        "values-it" to "CallVault è di nuovo aperto. Durante l’arresto alcune chiamate potrebbero non essere state registrate. Controlla lo stato della registrazione nella schermata principale.",
        "values-pl" to "CallVault jest znów otwarty. Podczas zatrzymania aplikacji część rozmów mogła się nie nagrać. Sprawdź stan nagrywania na ekranie głównym.",
        "values-pt-rBR" to "O CallVault foi reaberto. Algumas chamadas podem não ter sido gravadas enquanto ele estava parado. Confira o status da gravação na tela inicial.",
        "values-ru" to "CallVault снова открыт. Пока приложение было остановлено, некоторые звонки могли не записаться. Проверьте статус записи на главном экране.",
        "values-tr" to "CallVault yeniden açıldı. Uygulama durdurulmuşken bazı aramalar kaydedilmemiş olabilir. Ana ekranda kayıt durumunu kontrol edin.",
        "values-uk" to "CallVault знову відкрито. Поки застосунок був зупинений, деякі дзвінки могли не записатися. Перевірте статус запису на головному екрані.",
        "values-vi" to "CallVault đã mở lại. Một số cuộc gọi có thể chưa được ghi âm khi ứng dụng bị dừng. Kiểm tra trạng thái ghi âm trên màn hình chính.",
        "values-zh-rCN" to "CallVault 已重新打开。停止期间的通话可能未录音。请在主屏幕上查看录音状态。",
    )
}
