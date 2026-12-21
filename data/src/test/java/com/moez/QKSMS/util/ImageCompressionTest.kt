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
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageCompressionTest {

    /**
     * A fake JPEG encoder: bytes grow with the area, and quality 85 is about twice quality 55,
     * roughly like the real thing
     */
    private class FakeImage(private val bytesPerPixelAt85: Double = 0.25) {
        var side = 0
        val sides = mutableListOf<Int>()
        var encodes = 0

        fun resize(side: Int) {
            this.side = side
            sides += side
        }

        fun encode(quality: Int): Encoded {
            encodes++
            val factor = 0.5 + (quality - 55) / 60.0
            return Encoded(side, quality, (side * side * bytesPerPixelAt85 * factor).toInt())
        }
    }

    private data class Encoded(val side: Int, val quality: Int, val size: Int)

    private fun fit(image: FakeImage, maxBytes: Int, startSide: Int = 1600) = ImageCompression.fit(
        maxBytes, startSide, ImageCompression.MIN_SIDE, ImageCompression.JPEG_QUALITIES,
        image::resize, image::encode, Encoded::size
    )

    @Test
    fun keepsFullSizeAndBestQualityWhenItFits() {
        val result = fit(FakeImage(), maxBytes = 1_000_000)!!
        assertEquals(1600, result.side)
        assertEquals(85, result.quality)
    }

    @Test
    fun lowersQualityBeforeShrinking() {
        // 1600px is 640KB at 85 and 320KB at 55
        val result = fit(FakeImage(), maxBytes = 400_000)!!
        assertEquals(1600, result.side)
        assertTrue(result.quality < 85)
    }

    @Test
    fun shrinksWhenQualityAloneIsNotEnough() {
        val image = FakeImage()
        val result = fit(image, maxBytes = 100_000)!!
        assertTrue(result.size <= 100_000)
        assertTrue(result.side < 1600)
        // aims for a size that fits rather than creeping down. the real encoder is less
        // predictable, but it shouldn't take many tries
        assertTrue("took ${image.encodes} encodes", image.encodes <= 10)
    }

    @Test
    fun neverReturnsSomethingTooLarge() {
        for (maxBytes in listOf(20_000, 50_000, 123_456, 300_000, 640_000)) {
            val result = fit(FakeImage(), maxBytes)
            assertTrue(result == null || result.size <= maxBytes)
        }
    }

    @Test
    fun sidesAlwaysShrinkAndStayAboveTheMinimum() {
        val image = FakeImage()
        fit(image, maxBytes = 1)
        assertEquals(image.sides.sortedDescending().distinct(), image.sides)
        assertTrue(image.sides.all { it >= ImageCompression.MIN_SIDE })
        assertEquals(ImageCompression.MIN_SIDE, image.sides.last())
    }

    @Test
    fun givesUpWhenEvenTheSmallestSizeDoesNotFit() {
        assertNull(fit(FakeImage(), maxBytes = 1))
    }

    @Test
    fun smallImageThatDoesNotFitGivesUp() {
        // already smaller than the minimum, so there's nothing left to shrink
        assertNull(fit(FakeImage(bytesPerPixelAt85 = 10.0), maxBytes = 1000, startSide = 100))
    }

    @Test
    fun sharePassesUnusedBytesOnToLargerItems() {
        val maxBytesByItem = mutableMapOf<String, Int>()
        val sizes = mapOf("small" to 10, "large" to 1000)

        val result = ImageCompression.share(
            items = listOf("large", "small"),
            budget = 1000,
            weightOf = { sizes.getValue(it).toLong() },
            sizeOf = { it.length },
        ) { item, maxBytes ->
            maxBytesByItem[item] = maxBytes
            "x".repeat(minOf(sizes.getValue(item), maxBytes))
        }!!

        // the small one is done first, with half. the large one gets everything it left
        assertEquals(500, maxBytesByItem["small"])
        assertEquals(990, maxBytesByItem["large"])
        // results keep the original order
        assertEquals(listOf(990, 10), result.map { it.length })
    }

    @Test
    fun shareFailsIfAnyItemDoesNotFit() {
        val result = ImageCompression.share(
            items = listOf(1, 2, 3),
            budget = 1000,
            weightOf = { it.toLong() },
            sizeOf = { _: String -> 1 },
        ) { item, _ -> if (item == 2) null else "ok" }
        assertNull(result)
    }

    @Test
    fun shareWithNoLimitDoesNotOverflow() {
        val result = ImageCompression.share(
            items = listOf(1, 2),
            budget = Int.MAX_VALUE,
            weightOf = { it.toLong() },
            sizeOf = { _: Int -> 1 },
        ) { _, maxBytes -> maxBytes }!!
        assertTrue(result.all { it > 0 })
    }
}
