/*
 * Copyright (C) 2026
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The rule [PhoneNumberUtils.bestMatch] uses to pick a candidate. Number matching itself is
 * covered by the instrumented PhoneNumberUtilsTest, because it needs Android
 */
class BestMatchTest {

    private data class Candidate(val name: String, val exact: Boolean, val possible: Boolean)

    private fun select(vararg candidates: Candidate) = PhoneNumberUtils.selectBestMatch(
        candidates.toList(), isExact = { it.exact }, isPossible = { it.possible }
    )?.name

    @Test
    fun exactMatchWinsOverPossibleMatch() {
        assertEquals("exact", select(
            Candidate("possible", exact = false, possible = true),
            Candidate("exact", exact = true, possible = true)
        ))
    }

    @Test
    fun firstExactMatchWinsWhenThereAreSeveral() {
        // eg. two contacts with the same landline. the contacts query is sorted, so this is stable
        assertEquals("first", select(
            Candidate("first", exact = true, possible = true),
            Candidate("second", exact = true, possible = true)
        ))
    }

    @Test
    fun onlyPossibleMatchIsUsedWhenThereIsNoExactMatch() {
        // eg. a contact saved as "555-1234" for a conversation with "+1 415 555 1234"
        assertEquals("possible", select(
            Candidate("other", exact = false, possible = false),
            Candidate("possible", exact = false, possible = true)
        ))
    }

    @Test
    fun severalPossibleMatchesAreTooAmbiguousToUse() {
        // eg. a message from "555-1234", and contacts "+1 415 555 1234" and "+1 212 555 1234".
        // either could be it, so we'd only be guessing
        assertNull(select(
            Candidate("one", exact = false, possible = true),
            Candidate("two", exact = false, possible = true)
        ))
    }

    @Test
    fun noMatch() {
        assertNull(select(Candidate("other", exact = false, possible = false)))
        assertNull(select())
    }
}
