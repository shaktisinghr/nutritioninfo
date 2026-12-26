package com.example.nutritioninfo

import com.example.nutritioninfo.scoring.IngredientsFvlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IngredientsFvlParserTest {

    @Test
    fun extractsSingleIngredientPercentage() {
        val text = "Ingredients: Water, Tomato paste (60%), Sugar, Salt, Spices"
        assertEquals(60.0, IngredientsFvlParser.extractFruitVegPercent(text)!!, 0.001)
    }

    @Test
    fun extractsLeadingPercentageFormat() {
        val text = "100% Orange Juice from concentrate"
        assertEquals(100.0, IngredientsFvlParser.extractFruitVegPercent(text)!!, 0.001)
    }

    @Test
    fun sumsMultipleEligibleFruitAndVegPercentagesAndClampsTo100() {
        val multi = "Ingredients: Mango pulp (35%), Apple puree (25%), Water, Sugar"
        assertEquals(60.0, IngredientsFvlParser.extractFruitVegPercent(multi)!!, 0.001)

        val overHundred = "Ingredients: Tomato paste (70%), Carrot puree (50%)"
        assertEquals(100.0, IngredientsFvlParser.extractFruitVegPercent(overHundred)!!, 0.001)
    }

    @Test
    fun excludesPotatoesAndNutsPer2023Rules() {
        val potatoText = "Ingredients: Potato (50%), Sunflower Oil, Salt"
        assertNull(IngredientsFvlParser.extractFruitVegPercent(potatoText))

        val nutsText = "Ingredients: Almonds (30%), Sugar, Cocoa"
        assertNull(IngredientsFvlParser.extractFruitVegPercent(nutsText))
    }

    @Test
    fun returnsNullWhenNoFruitVegPercentagePresent() {
        val plain = "Ingredients: Wheat flour, Sugar, Palm oil, Salt"
        assertNull(IngredientsFvlParser.extractFruitVegPercent(plain))
        assertNull(IngredientsFvlParser.extractFruitVegPercent(""))
    }
}
