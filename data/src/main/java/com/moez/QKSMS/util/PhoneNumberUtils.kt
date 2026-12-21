/*
 * Copyright (C) 2019 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.util

import android.content.Context
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import io.michaelrocks.libphonenumber.android.PhoneNumberUtil
import io.michaelrocks.libphonenumber.android.Phonenumber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PhoneNumberUtils(
    context: Context,
    /** The country this phone is in, for numbers written without a country code. Empty if unknown */
    private val homeRegion: String
) {

    @Inject
    constructor(context: Context) : this(context, homeRegionOf(context))

    private val countryCode = Locale.getDefault().country
    private val phoneNumberUtil = PhoneNumberUtil.createInstance(context)

    /**
     * Whether [first] and [second] are the same number, allowing for formatting, a missing country
     * code and a national prefix (eg. "+1 415 555 1234", "(415) 555-1234", "1 415 555 1234").
     *
     * A number that is only a shortened form of the other doesn't count: "555-1234" could be
     * "+1 415 555 1234" or "+1 212 555 1234", which are different people. Use this for anything
     * that decides who a message goes to, which conversation it's in, or whether it's blocked
     */
    fun isSameNumber(first: String, second: String): Boolean =
        matchType(first, second) >= PhoneNumberUtil.MatchType.NSN_MATCH

    /**
     * Like [isSameNumber], but also true if one number could be a shortened form of the other.
     * Only for searching, and for showing a name through [bestMatch] when nothing matches exactly
     */
    fun isPossiblySameNumber(first: String, second: String): Boolean =
        matchType(first, second) >= PhoneNumberUtil.MatchType.SHORT_NSN_MATCH

    /**
     * The candidate with a number that is the same as [address], for showing a name or picture.
     *
     * An exact match ([isSameNumber]) always wins, and the first one is used if there are several.
     * Only if nothing matches exactly, a candidate whose number could be a shortened form of
     * [address] ([isPossiblySameNumber]) is used, and only if it's the only one, so the name is
     * never a guess between people. Never use this to decide who a message goes to
     */
    fun <T> bestMatch(address: String, candidates: Iterable<T>, numbersOf: (T) -> Iterable<String>): T? =
        selectBestMatch(
            candidates,
            isExact = { candidate -> numbersOf(candidate).any { isSameNumber(address, it) } },
            isPossible = { candidate -> numbersOf(candidate).any { isPossiblySameNumber(address, it) } }
        )

    private fun matchType(first: String, second: String): PhoneNumberUtil.MatchType {
        // also covers alphanumeric sender ids, eg. "Vi-CARE-S" and "ViCARES"
        val normalizedFirst = normalizeNumber(first)
        val normalizedSecond = normalizeNumber(second)
        if (normalizedFirst.equals(normalizedSecond, true)) {
            return PhoneNumberUtil.MatchType.EXACT_MATCH
        }

        // android's check is loose (it accepts a shorter number that ends the same way) but it
        // rejects numbers that only share a few trailing digits, which libphonenumber doesn't
        if (!PhoneNumberUtils.compare(first, second)) {
            return PhoneNumberUtil.MatchType.NO_MATCH
        }

        val asWritten = phoneNumberUtil.isNumberMatch(normalizedFirst, normalizedSecond)

        // with no "+" on either number, libphonenumber can't tell that the 1 in "1 415 555 0123"
        // is a country code, and calls it a shortened form of "415 555 0123". Read both as dialled
        // from this phone's country, which is what the carrier does, and keep the better result
        val inHomeRegion = homeRegionMatch(first, second) ?: return asWritten
        return maxOf(asWritten, inHomeRegion)
    }

    private fun homeRegionMatch(first: String, second: String): PhoneNumberUtil.MatchType? {
        if (homeRegion.isEmpty() || first.contains('+') || second.contains('+')) {
            return null
        }

        val parsedFirst = tryOrNull(false) { phoneNumberUtil.parse(first, homeRegion) } ?: return null
        val parsedSecond = tryOrNull(false) { phoneNumberUtil.parse(second, homeRegion) } ?: return null
        return phoneNumberUtil.isNumberMatch(parsedFirst, parsedSecond)
    }

    fun isPossibleNumber(number: CharSequence): Boolean {
        return parse(number) != null
    }

    fun isReallyDialable(digit: Char): Boolean {
        return PhoneNumberUtils.isReallyDialable(digit)
    }

    fun formatNumber(number: CharSequence): String {
        // PhoneNumberUtil doesn't maintain country code input
        return PhoneNumberUtils.formatNumber(number.toString(), countryCode) ?: number.toString()
    }

    fun normalizeNumber(number: String): String =
        number.filter { it.isLetterOrDigit() || it in "+*#" }

    companion object {

        /**
         * The SIM's country, else the network's, else the language setting's. Upper case, as
         * libphonenumber wants it, or empty if none is known
         */
        private fun homeRegionOf(context: Context): String {
            val telephony = context.getSystemService(TelephonyManager::class.java)
            return listOfNotNull(
                tryOrNull(false) { telephony?.simCountryIso },
                tryOrNull(false) { telephony?.networkCountryIso },
                Locale.getDefault().country
            )
                .firstOrNull { it.length == 2 }
                ?.uppercase(Locale.ROOT)
                ?: ""
        }

        /**
         * The selection rule behind [bestMatch], separate from number parsing so it can be tested
         */
        fun <T> selectBestMatch(
            candidates: Iterable<T>,
            isExact: (T) -> Boolean,
            isPossible: (T) -> Boolean
        ): T? {
            candidates.firstOrNull(isExact)?.let { return it }

            val possible = candidates.filter(isPossible)
            return possible.singleOrNull()
        }

    }

    private fun parse(number: CharSequence): Phonenumber.PhoneNumber? {
        return tryOrNull(false) { phoneNumberUtil.parse(number, countryCode) }
    }

}
