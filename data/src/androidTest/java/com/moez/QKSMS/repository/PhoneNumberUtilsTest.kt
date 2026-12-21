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
package dev.octoshrimpy.quik.repository

import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import dev.octoshrimpy.quik.util.PhoneNumberUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class PhoneNumberUtilsTest {

    private val context = InstrumentationRegistry.getInstrumentation().context
    private val phoneNumberUtils = PhoneNumberUtils(context, "US")

    @Before
    fun setup() {
        Locale.setDefault(Locale.US)
    }

    @Test
    fun isSameNumber_identicalNumbers_returnsTrue() {
        assertTrue(phoneNumberUtils.isSameNumber("+1 415 555 1234", "+1 415 555 1234"))
    }

    @Test
    fun isSameNumber_identicalNsnsWithOneMissingCountryCode_returnsTrue() {
        assertTrue(phoneNumberUtils.isSameNumber("+1 415 555 1234", "415 555 1234"))
        assertTrue(phoneNumberUtils.isSameNumber("+1 415 555 1234", "(415) 555-1234"))
    }

    @Test
    fun isSameNumber_identicalNsnsWithOnePoorlyFormattedCountryCode_returnsTrue() {
        // this used to use the made up area code 123, which libphonenumber only matches as a
        // possible shortened number, not as the same number
        assertTrue(phoneNumberUtils.isSameNumber("+1 415 555 1234", "1 415 555 1234"))
    }

    @Test
    fun isSameNumber_identicalFullNationalNsnsWithOneMissingCountryCode_returnsTrue() {
        assertTrue(phoneNumberUtils.isSameNumber("+61 4 1234 5678", "04 1234 5678"))
        assertTrue(phoneNumberUtils.isSameNumber("+44 7911 123456", "07911 123456"))
        assertTrue(phoneNumberUtils.isSameNumber("+49 151 12345678", "0151 12345678"))
    }

    @Test
    fun isSameNumber_countryCodeWithoutPlus_returnsTrue() {
        // the provider can store a number as "1 (415) 555-0123" while compose has "4155550123".
        // with no "+" on either, libphonenumber alone only calls this a shortened form
        assertTrue(phoneNumberUtils.isSameNumber("4155550123", "1 (415) 555-0123"))
        assertTrue(phoneNumberUtils.isSameNumber("1 (415) 555-0123", "(415) 555-0123"))
        assertTrue(phoneNumberUtils.isSameNumber("14155550123", "4155550123"))
    }

    @Test
    fun isSameNumber_countryCodeWithoutPlus_differentNumber_returnsFalse() {
        assertFalse(phoneNumberUtils.isSameNumber("1 (415) 555-0123", "(212) 555-0123"))
        assertFalse(phoneNumberUtils.isSameNumber("1 415 555 1234", "555-1234"))
    }

    @Test
    fun isSameNumber_otherCountryNationalFormat_stillMatchesWithForeignHomeRegion() {
        // reading numbers as dialled from home must not lose matches the written form already had
        val inUk = PhoneNumberUtils(context, "GB")
        assertTrue(inUk.isSameNumber("+1 415 555 1234", "415 555 1234"))
        assertTrue(inUk.isSameNumber("07911 123456", "7911 123456"))
        assertTrue(inUk.isSameNumber("07911 123456", "+44 7911 123456"))
    }

    @Test
    fun isSameNumber_numberWithoutAreaCode_returnsFalse() {
        // "555-1234" could be in any area code, so it isn't the same as a full number
        assertFalse(phoneNumberUtils.isSameNumber("555-1234", "+1 415 555 1234"))
        assertFalse(phoneNumberUtils.isSameNumber("5551234", "+1 212 555 1234"))
    }

    @Test
    fun isSameNumber_bothWithoutAreaCode_returnsTrue() {
        assertTrue(phoneNumberUtils.isSameNumber("555-1234", "5551234"))
    }

    @Test
    fun isSameNumber_differentAreaCodes_returnsFalse() {
        assertFalse(phoneNumberUtils.isSameNumber("+1 415 555 1234", "+1 212 555 1234"))
    }

    @Test
    fun isSameNumber_InvalidShortNsnMatch_returnsFalse() {
        assertFalse(phoneNumberUtils.isSameNumber("+1 415 555 1234", "51234"))
    }

    @Test
    fun isSameNumber_unequalNumbers_returnsFalse() {
        assertFalse(phoneNumberUtils.isSameNumber("415 555 1234", "212 555 9876"))
    }

    @Test
    fun isSameNumber_formatted_SenderID_returnsTrue() {
        assertTrue(phoneNumberUtils.isSameNumber("Vi-CARE-S", "ViCARES"))
    }

    @Test
    fun isSameNumber_different_SenderID_returnsFalse() {
        assertFalse(phoneNumberUtils.isSameNumber("VM-ViCARE-S", "VZ-ViCARE-S"))
    }

    @Test
    fun isPossiblySameNumber_numberWithoutAreaCode_returnsTrue() {
        assertTrue(phoneNumberUtils.isPossiblySameNumber("555-1234", "+1 415 555 1234"))
    }

    @Test
    fun isPossiblySameNumber_differentAreaCodes_returnsFalse() {
        assertFalse(phoneNumberUtils.isPossiblySameNumber("+1 415 555 1234", "+1 212 555 1234"))
    }

    @Test
    fun bestMatch_prefersExactMatch() {
        val candidates = listOf("555-1234", "(415) 555-1234")
        assertEquals("(415) 555-1234",
            phoneNumberUtils.bestMatch("+1 415 555 1234", candidates) { listOf(it) })
    }

    @Test
    fun bestMatch_usesOnlyPossibleMatchWhenNoExactMatch() {
        val candidates = listOf("555-1234", "+1 212 555 9876")
        assertEquals("555-1234",
            phoneNumberUtils.bestMatch("+1 415 555 1234", candidates) { listOf(it) })
    }

    @Test
    fun bestMatch_ambiguousPossibleMatches_returnsNull() {
        val candidates = listOf("+1 415 555 1234", "+1 212 555 1234")
        assertNull(phoneNumberUtils.bestMatch("555-1234", candidates) { listOf(it) })
    }

}
