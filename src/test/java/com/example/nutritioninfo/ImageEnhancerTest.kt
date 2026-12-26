package com.example.nutritioninfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageEnhancerTest {

    @Test
    fun estimateDarkBackgroundDetectsDarkAndLightDistributions() {
        val darkLabel = intArrayOf(20, 25, 30, 35, 40, 230, 240)
        val lightLabel = intArrayOf(210, 220, 230, 240, 245, 15, 25)
        assertTrue(ImageEnhancer.estimateDarkBackground(darkLabel))
        assertFalse(ImageEnhancer.estimateDarkBackground(lightLabel))
        assertFalse(ImageEnhancer.estimateDarkBackground(intArrayOf()))
    }

    @Test
    fun stretchLuminanceExpandsDynamicRangeAndSupportsInversion() {
        val lowContrast = intArrayOf(100, 110, 120, 130, 140, 150)
        val stretched = ImageEnhancer.stretchLuminance(lowContrast, invert = false)
        assertTrue("Expected darkest pixel stretched near 0, got ${stretched.first()}", stretched.first() <= 10)
        assertTrue("Expected brightest pixel stretched near 255, got ${stretched.last()}", stretched.last() >= 245)

        val inverted = ImageEnhancer.stretchLuminance(lowContrast, invert = true)
        assertEquals(255 - stretched.first(), inverted.first())
        assertEquals(255 - stretched.last(), inverted.last())
    }

    @Test
    fun stretchLuminanceHandlesFlatUniformInputWithoutNaNOrCrash() {
        val flat = intArrayOf(128, 128, 128, 128)
        val stretched = ImageEnhancer.stretchLuminance(flat, invert = false)
        assertTrue(stretched.all { it == 128 })

        val inverted = ImageEnhancer.stretchLuminance(flat, invert = true)
        assertTrue(inverted.all { it == 127 })

        assertEquals(0, ImageEnhancer.stretchLuminance(intArrayOf(), invert = false).size)
    }
}
