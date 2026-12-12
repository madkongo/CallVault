/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import android.telephony.TelephonyManager
import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.Phonenumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * A singleton manager for handling phone number parsing and validation, also include an implementation of Google libphonenumber library for Android.
 * To comply with FAQ recommendations most methods are suspend functions to ensure they do not block the main UI thread.
 * https://github.com/google/libphonenumber/blob/master/FAQ.md#system-considerations
 */
class PhoneNumberManager private constructor(context: Context) {
    /** Store the application context to avoid passing it around and to prevent memory leaks. */
    private val appContext: Context = context.applicationContext
    /** The asset-loaded library; [NumberMatch] reads numbers with it (#192). */
    internal val phoneUtil: PhoneNumberUtil

    /**
     * Initializes the PhoneNumberUtil instance.
     * This instance overrides the default metadata loading mechanism to load from the app's assets,
     * as recommended by the FAQ at https://github.com/google/libphonenumber/blob/master/FAQ.md#optimize-loads for Android Apps
     */
    init {
        // The library passes paths like "/com/google/i18n/phonenumbers/data/PhoneNumberMetadataProto_US"; our Gradle task
        // flattened the files into "phonenumber_data/", so the guard hands us the file name. On a no-load thread (the
        // app-call start check on main, G03-B r2) the guard refuses instead of reading.
        val assetLoader = NumberDataGuard.loader { fileName -> appContext.assets.open("phonenumber_data/$fileName") }
        phoneUtil = PhoneNumberUtil.createInstance(assetLoader)
    }

    companion object {
        private const val TAG = "CV:PhoneNumberManager"

        // Singleton instance management
        @Volatile
        private var INSTANCE: PhoneNumberManager? = null

        /**
         * The instance if one was already built, never building it: the first build runs libphonenumber's static set-up
         * (several regexes), which must not happen on the app-call start path on main (G03-B r2, Kotlin M1).
         */
        fun peek(): PhoneNumberManager? = INSTANCE

        @androidx.annotation.VisibleForTesting
        internal fun resetForTest() { INSTANCE = null }

        /**
         * Gets the singleton instance of PhoneNumberManager.
         */
        fun getInstance(context: Context): PhoneNumberManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: PhoneNumberManager(context.applicationContext).also { INSTANCE = it }
            }
        }

        /**
         * Sanitizes the OEM phone number received from the OS. From online research, it seems OEM send phone number in different
         * formats. This method performs changes to:
         * 1. Trim whitespace and converting to lowercase for uniformity.
         * 2. Checking against a list of known/potential anonymous tokens (e.g., "unknown", "private", "+anonymous")
         * @return A sanitized phone number string, or null if the input is considered anonymous/unknown.
         */
        fun sanitizeOemNumber(number: String?): String? {
            if (number == null) return null
            val lower = number.trim().lowercase()
            val anonymousTokens = listOf("+anonymous", "anonymous", "unknown", "private", "+", "#", "")
            if (anonymousTokens.contains(lower)) return null
            return number
        }

        /** Every Unicode decimal digit of [text] as its ASCII digit, everything else dropped (C81, N2-138). */
        fun asciiDigits(text: String): String = buildString {
            for (c in text) {
                val d = Character.digit(c, 10)
                if (d >= 0) append('0' + d)
            }
        }

        /**
         * Normalizes a phone number by removing all non-digit characters, while preserving a leading '+' if present.
         * Example: "+1 (202) 555-0173" would become "+12025550173", and "202-555-0173" would become "2025550173".
         */
        fun normalisePhoneNumber(phoneNumber: String): String {
            val trimmed = phoneNumber.trim()
            // Every Unicode decimal digit (Persian, Arabic-Indic, Bengali...) is mapped to its ASCII value, so a contact
            // saved with such digits equals the ASCII number telephony reports (C81). Non-digits are dropped.
            val digits = buildString {
                for (c in trimmed) {
                    val d = Character.digit(c, 10)
                    if (d >= 0) append('0' + d)
                }
            }
            return if (trimmed.startsWith("+")) "+$digits" else digits
        }
    }

    /**
     * Determines the device's country ISO code using a multi-step approach:
     * 1. Network Country ISO: Based on the current cellular network, which reflects the user's physical location.
     * 2. SIM Country ISO: Based on the SIM card's home country, which is useful if the user is offline but has a SIM card.
     * 3. Locale Country: Based on the device's default locale, which serves as a fallback for tablets or devices in airplane mode without SIM cards.
     * @param context The context used to access the TelephonyManager. **Use the application context to avoid memory leaks**.
     * @return The determined country ISO code in uppercase (e.g., "US", "GB"). If all methods fail, it will return an empty string.
     */
    fun getDeviceCountryIso(): String {
        val telephonyManager = appContext.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

        val networkIso = runCatching { telephonyManager.networkCountryIso }.getOrNull()
        if (!networkIso.isNullOrBlank()) return networkIso.lowercase()

        val simIso = runCatching { telephonyManager.simCountryIso }.getOrNull()
        if (!simIso.isNullOrBlank()) return simIso.lowercase()

        return Locale.getDefault().country.lowercase()
    }

    /**
     * The home country for reading a national number, with where it came from (#192, R3-5): the SIM's country first
     * (the user's own numbering plan, even when roaming), then the network's, then the phone's language setting, which
     * is only a guess ([HomeRegion.Source.LOCALE]). Read fresh each time: a SIM can be swapped and, after a boot, the
     * SIM and network answers arrive late.
     */
    fun homeRegion(): HomeRegion {
        val tm = runCatching { appContext.getSystemService(TelephonyManager::class.java) }.getOrNull()
        runCatching { tm?.simCountryIso }.getOrNull()?.takeIf { it.isNotBlank() }
            ?.let { return HomeRegion(it.uppercase(Locale.ROOT), HomeRegion.Source.SIM) }
        runCatching { tm?.networkCountryIso }.getOrNull()?.takeIf { it.isNotBlank() }
            ?.let { return HomeRegion(it.uppercase(Locale.ROOT), HomeRegion.Source.NETWORK) }
        Locale.getDefault().country.takeIf { it.isNotBlank() }
            ?.let { return HomeRegion(it.uppercase(Locale.ROOT), HomeRegion.Source.LOCALE) }
        return HomeRegion(null, HomeRegion.Source.NONE)
    }

    /**
     * Parses a raw phone number string into a structured [Phonenumber.PhoneNumber] object using the specified default region.
     * @param rawNumber The raw phone number string to parse (e.g., "202-555-0173").
     * @param defaultRegion The default region ISO code to use for parsing (e.g., "US"). If not provided, it will default to the device's country ISO.
     * @return A [Phonenumber.PhoneNumber] object if parsing is successful, or null if parsing fails.
     */
    suspend fun parsePhoneNumber(rawNumber: String, defaultRegion: String = getDeviceCountryIso()): Phonenumber.PhoneNumber? = withContext(Dispatchers.Default) {
        return@withContext try {
            phoneUtil.parse(rawNumber, defaultRegion.uppercase())
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error parsing phone number: ${e.message}", e)
            null
        }
    }

    /**
     * Formats the provided phone number into E.164 format if it is valid.
     * @param phoneNumber The structured phone number object to format.
     * @return The formatted phone number in E.164 format.
     */
    suspend fun formatToE164(phoneNumber: Phonenumber.PhoneNumber): String? = withContext(Dispatchers.Default) {
        return@withContext phoneUtil.format(phoneNumber, PhoneNumberUtil.PhoneNumberFormat.E164)
    }

    /**
     * Checks whether the parsed number is a valid, fully-dialable subscriber number for its region.
     * Short codes and carrier service numbers (e.g. the FR "123" voicemail code) are NOT valid here,
     * even though they parse successfully.
     * @param phoneNumber The structured phone number object to validate.
     * @return True only for numbers that match a real numbering plan.
     */
    suspend fun isValidNumber(phoneNumber: Phonenumber.PhoneNumber): Boolean = withContext(Dispatchers.Default) {
        return@withContext phoneUtil.isValidNumber(phoneNumber)
    }

    /**
     * Extracts the region code (ISO country code) from a phone number.
     * @param phoneNumber The phone number to check.
     * @return The region code (e.g., "FR", "US").
     */
    suspend fun getRegionCode(phoneNumber: Phonenumber.PhoneNumber): String? = withContext(Dispatchers.Default) {
        return@withContext phoneUtil.getRegionCodeForNumber(phoneNumber)
    }

    /**
     * Checks if a phone number belongs to a different country than the one provided.
     * Use this to detect if a call is "Cross-Region".
     * @param phoneNumber The incoming/outgoing phone number object.
     * @param compareCountryIso The ISO code to compare against (e.g., your home country).
     * @return True if the number's region is different from the provided ISO code, false if it's the same or if the number is invalid.
     */
    suspend fun isNumberFromDifferentCountry(phoneNumber: Phonenumber.PhoneNumber, compareCountryIso: String = getDeviceCountryIso()): Boolean {
        val numberRegion = getRegionCode(phoneNumber)
        return numberRegion != null && !numberRegion.equals(compareCountryIso, ignoreCase = true)
    }
}
