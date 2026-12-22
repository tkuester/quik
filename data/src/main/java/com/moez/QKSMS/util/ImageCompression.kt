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

import kotlin.math.sqrt

/**
 * How images are made to fit in an MMS. Kept free of Android classes so it can be unit tested:
 * the actual decoding and encoding is passed in
 */
object ImageCompression {

    /** JPEG qualities to try at each size, best first. Below ~55 artifacts get obvious */
    val JPEG_QUALITIES = listOf(85, 75, 65, 55)

    /** Smaller than this (longest side, in pixels) isn't worth sending */
    const val MIN_SIDE = 256

    /**
     * The best encoding that fits in [maxBytes]: the largest size, then the best quality at it.
     *
     * Every quality is tried at a size before shrinking, because lowering quality a little costs
     * less detail than lowering resolution. [resize] is called with the longest side to use next,
     * always smaller than the last, starting with [startSide]. [encode] encodes the current size at
     * a quality. Returns null if even [minSide] at the lowest quality doesn't fit
     */
    fun <T : Any> fit(
        maxBytes: Int,
        startSide: Int,
        minSide: Int,
        qualities: List<Int>,
        resize: (side: Int) -> Unit,
        encode: (quality: Int) -> T,
        sizeOf: (T) -> Int
    ): T? {
        var side = startSide
        while (true) {
            resize(side)

            var smallest = Int.MAX_VALUE
            for (quality in qualities) {
                val encoded = encode(quality)
                val size = sizeOf(encoded)
                if (size <= maxBytes) return encoded

                smallest = minOf(smallest, size)

                // lowering quality alone won't get there, don't waste time trying
                if (size > maxBytes.toLong() * 3) break
            }

            if (side <= minSide) return null

            // bytes grow with the area, so aim for a side that should fit. but shrink by at least
            // 15%, so it always gets closer, and at most by half, so each resize stays sharp
            val estimate = (side * sqrt(maxBytes.toDouble() / smallest) * 0.95).toInt()
            side = estimate
                .coerceIn(side / 2, (side * 0.85).toInt())
                .coerceAtLeast(minSide)
        }
    }

    /**
     * Compresses [items] to share [budget] bytes. Items are done one at a time, smallest
     * ([weightOf]) first, and each gets an equal share of what's left. So the bytes a small image
     * doesn't need go to the bigger ones after it.
     *
     * Returns the results in the order of [items], or null as soon as one doesn't fit ([compress]
     * returns null)
     */
    fun <I, T : Any> share(
        items: List<I>,
        budget: Int,
        weightOf: (I) -> Long,
        sizeOf: (T) -> Int,
        compress: (item: I, maxBytes: Int) -> T?
    ): List<T>? {
        val results = MutableList<T?>(items.size) { null }
        var remaining = budget.toLong()

        items.indices
            .sortedBy { index -> weightOf(items[index]) }
            .forEachIndexed { done, index ->
                val share = (remaining / (items.size - done)).coerceIn(0, Int.MAX_VALUE.toLong())
                val result = compress(items[index], share.toInt()) ?: return null
                remaining -= sizeOf(result)
                results[index] = result
            }

        return results.map { it!! }
    }

    /**
     * Groups [items] into as few messages as they fit in, keeping their order. Each item is added
     * to the current group while the group's sizes ([sizeOf]) still fit in its budget, else it
     * starts a new group. The first group has [firstBudget] bytes (it also carries the text), the
     * others [budget].
     *
     * An item bigger than the budget goes in a group of its own, and so does one whose size is
     * unknown ([sizeOf] returns null, eg. because it couldn't be read)
     */
    fun <I> pack(
        items: List<I>,
        firstBudget: Int,
        budget: Int,
        sizeOf: (I) -> Long?
    ): List<List<I>> {
        val groups = mutableListOf<List<I>>()
        var current = mutableListOf<I>()
        var currentSize = 0L

        fun close() {
            if (current.isNotEmpty()) groups += current
            current = mutableListOf()
            currentSize = 0
        }

        for (item in items) {
            val size = sizeOf(item)
            if (size == null) {
                close()
                groups += listOf(item)
                continue
            }

            val groupBudget = if (groups.isEmpty()) firstBudget else budget
            if (current.isNotEmpty() && (currentSize + size > groupBudget)) close()

            current += item
            currentSize += size
        }
        close()

        return groups
    }
}
