package com.example.nutritioninfo

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.roundToInt

/**
 * Image enhancement helpers for low-contrast or light-on-dark nutrition labels
 * (e.g. white text on purple/red packaging).
 *
 * Pure luminance functions are separated from [Bitmap] wrappers so they can be
 * unit-tested on the JVM without Robolectric or a device.
 */
internal object ImageEnhancer {
    private const val DARK_BACKGROUND_MEDIAN_THRESHOLD = 110
    private const val LOW_PERCENTILE = 0.02
    private const val HIGH_PERCENTILE = 0.98
    private const val SAMPLE_TARGET_EDGE = 64

    fun estimateDarkBackground(luminances: IntArray): Boolean {
        if (luminances.isEmpty()) return false
        val sorted = luminances.copyOf().also { it.sort() }
        val median = sorted[sorted.size / 2]
        return median < DARK_BACKGROUND_MEDIAN_THRESHOLD
    }

    /**
     * Applies a 2nd–98th percentile linear contrast stretch to [0..255],
     * optionally inverting (`255 - v`) for light-on-dark labels.
     */
    fun stretchLuminance(luminances: IntArray, invert: Boolean): IntArray {
        if (luminances.isEmpty()) return IntArray(0)
        val sorted = luminances.copyOf().also { it.sort() }
        val lowIdx = ((sorted.size - 1) * LOW_PERCENTILE).toInt().coerceIn(0, sorted.lastIndex)
        val highIdx = ((sorted.size - 1) * HIGH_PERCENTILE).toInt().coerceIn(0, sorted.lastIndex)
        val low = sorted[lowIdx]
        val high = sorted[highIdx]
        val range = (high - low).coerceAtLeast(1)

        val out = IntArray(luminances.size)
        for (i in luminances.indices) {
            val stretched = if (high <= low) {
                luminances[i].coerceIn(0, 255)
            } else {
                (((luminances[i] - low).toFloat() / range) * 255f).roundToInt().coerceIn(0, 255)
            }
            out[i] = if (invert) 255 - stretched else stretched
        }
        return out
    }

    fun isDarkBackground(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val stepX = maxOf(1, w / SAMPLE_TARGET_EDGE)
        val stepY = maxOf(1, h / SAMPLE_TARGET_EDGE)
        val samples = IntArray(((w + stepX - 1) / stepX) * ((h + stepY - 1) / stepY))
        var idx = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val pixel = bitmap.getPixel(x, y)
                samples[idx++] = luminanceOf(pixel)
                x += stepX
            }
            y += stepY
        }
        return estimateDarkBackground(if (idx == samples.size) samples else samples.copyOf(idx))
    }

    fun toEnhancedGrayscale(bitmap: Bitmap, invert: Boolean): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val count = w * h
        val pixels = IntArray(count)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val luminances = IntArray(count)
        for (i in 0 until count) {
            luminances[i] = luminanceOf(pixels[i])
        }
        val stretched = stretchLuminance(luminances, invert)
        for (i in 0 until count) {
            val g = stretched[i]
            pixels[i] = Color.rgb(g, g, g)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun luminanceOf(argb: Int): Int {
        val r = Color.red(argb)
        val g = Color.green(argb)
        val b = Color.blue(argb)
        // Standard Rec. 601 luma approximation
        return (0.299f * r + 0.587f * g + 0.114f * b).roundToInt().coerceIn(0, 255)
    }
}
