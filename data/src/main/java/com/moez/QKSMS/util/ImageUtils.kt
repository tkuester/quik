/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ImageUtils {

    fun getScaledGif(context: Context, uri: Uri, maxWidth: Int, maxHeight: Int, quality: Int = 90): ByteArray {
        val gif = GlideApp
                .with(context)
                .asGif()
                .load(uri)
                .centerInside()
                .encodeQuality(quality)
                .submit(maxWidth, maxHeight)
                .get()

        val outputStream = ByteArrayOutputStream()
        GifEncoder(context, GlideApp.get(context).bitmapPool).encodeTransformedToStream(gif, outputStream)
        return outputStream.toByteArray()
    }

    /**
     * Encodes the image at [uri] as a JPEG of at most [maxBytes], no larger than [maxSide] on its
     * longest side (see [ImageCompression.fit]). Returns null if it can't be made small enough.
     * Throws if the image can't be read.
     *
     * The image is decoded once, already scaled down and rotated the right way up. Quality and
     * size are then lowered from that copy, so the file isn't read again. Glide's own byte output
     * isn't used, because it always writes JPEG quality 100, which is 2-3 times bigger than needed
     */
    fun getCompressedJpeg(
        context: Context,
        uri: Uri,
        maxBytes: Int,
        maxSide: Int,
        qualities: List<Int>
    ): ByteArray? {
        val target = GlideApp
            .with(context)
            .asBitmap()
            .load(uri)
            .diskCacheStrategy(DiskCacheStrategy.NONE)
            .skipMemoryCache(true)
            // a software bitmap, so it can be drawn and compressed
            .format(DecodeFormat.PREFER_ARGB_8888)
            .disallowHardwareConfig()
            .centerInside()
            .submit(maxSide, maxSide)

        try {
            val decoded = target.get()
            var current: Bitmap? = null
            val output = ByteArrayOutputStream()

            try {
                return ImageCompression.fit(
                    maxBytes = maxBytes,
                    startSide = max(decoded.width, decoded.height),
                    minSide = ImageCompression.MIN_SIDE,
                    qualities = qualities,
                    resize = { side ->
                        val next = when {
                            // the first time, use the decoded image as it is if we can
                            (current == null) && !needsRedraw(decoded) -> decoded
                            else -> redraw(current ?: decoded, side)
                        }
                        current?.takeIf { it !== decoded }?.recycle()
                        current = next
                    },
                    encode = { quality ->
                        output.reset()
                        current!!.compress(Bitmap.CompressFormat.JPEG, quality, output)
                        output.toByteArray()
                    },
                    sizeOf = { it.size }
                )
            } finally {
                current?.takeIf { it !== decoded }?.recycle()
            }
        } finally {
            // gives the decoded bitmap back to glide
            GlideApp.with(context).clear(target)
        }
    }

    /** The pixel count of the image at [uri], without decoding it. 0 if it can't be read */
    fun getPixelCount(context: Context, uri: Uri): Long = try {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        }
        max(options.outWidth, 0).toLong() * max(options.outHeight, 0)
    } catch (e: Exception) {
        0
    }

    // JPEG has no transparency, and transparent pixels would come out black. and an ultra hdr
    // photo (android 14+) carries a gain map that most MMS recipients can't show, so it would only
    // use up bytes. drawing onto a new white bitmap fixes both
    private fun needsRedraw(bitmap: Bitmap): Boolean =
        bitmap.hasAlpha() ||
                ((android.os.Build.VERSION.SDK_INT >= 34) && bitmap.hasGainmap())

    /**
     * Draws [source] onto a new white bitmap with [side] as its longest side (never larger than
     * [source]). The new bitmap has no transparency and no gain map
     */
    private fun redraw(source: Bitmap, side: Int): Bitmap {
        val scale = min(1f, side.toFloat() / max(source.width, source.height))
        val width = max(1, (source.width * scale).roundToInt())
        val height = max(1, (source.height * scale).roundToInt())

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(false)
            Canvas(this).apply {
                drawColor(Color.WHITE)
                drawBitmap(source, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
            }
        }
    }

}
