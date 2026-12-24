package com.example.nutritioninfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NutritionLabelParserTest {
    private fun cell(text: String, x: Int, y: Int, height: Int = 15) =
        LabelLine(text, x, x + text.length * 6, y, height)

    private fun parse(vararg cells: LabelLine) = NutritionLabelParser.parseLines(cells.toList())
        .nutrients.mapValues { it.value.value }

    @Test
    fun alignsSeparateBlocksAcrossRowBoundariesWithoutBorrowingTheNextValue() {
        val values = parse(
            cell("Per 100 g", 180, 8), cell("Protein", 5, 24),
            cell("Trans fatty acids", 5, 40), cell("Saturated fatty acids", 5, 56),
            cell("9.8ğ", 185, 55), cell("4.7 g", 185, 26), cell("7%", 270, 40)
        )
        assertEquals(mapOf("Protein" to 4.7, "Saturated Fat" to 9.8), values)
    }

    @Test
    fun separatesSideBySideTablesAndIgnoresNumbersInNames() {
        val values = parse(
            cell("Total Fat", 10, 237), cell("23.44g Protein(N x 6.25) 6:61g", 240, 240),
            cell("Saturated Fatty Acids", 10, 261), cell("22.7g Sugar", 250, 259), cell("17.69g", 440, 260),
            cell("Trans Fatty Acids (g/100gm)", 10, 283), cell("<0.5g", 250, 280)
        )
        assertEquals(mapOf("Fat" to 23.44, "Protein" to 6.61, "Saturated Fat" to 22.7,
            "Sugars" to 17.69, "Trans Fat" to 0.5), values)
    }

    @Test
    fun distinguishesMisreadUnitsFromRealDigitsAndPrefixedAddedSugarValues() {
        val values = parse(
            cell("Trans Fat / Gras trans Og", 10, 50), cell("Total Carbohydrate / Glucides totaux 589", 10, 75),
            cell("Total Sugars 19g", 10, 100), cell("Includes 8g Added Sugars 16%", 10, 120),
            cell("Protein 9.09g", 10, 140), cell("Sodium 589mg", 10, 160)
        )
        assertEquals(mapOf("Trans Fat" to 0.0, "Carbohydrate" to 58.0, "Sugars" to 19.0,
            "Added Sugars" to 8.0, "Protein" to 9.09, "Sodium" to 589.0), values)
    }

    @Test
    fun recoversDenseGramColumnWithoutUsingTheMilkOrRdaColumn() {
        val values = parse(
            cell("Per 1009", 180, 20), cell("Per 30 - 200ml", 320, 20),
            cell("Total Fat", 10, 45), cell("4.0 1%", 180, 45), cell("9.9g", 320, 45),
            cell("Saturated EATTY ACIDS", 10, 65), cell("15 2", 180, 65),
            cell("Total Sugars", 10, 85), cell("265", 180, 85),
            cell("OF WHICH AODED SUIGARS", 10, 105), cell("2500 15%", 180, 105),
            cell("Dietary Fibre", 10, 125), cell("609", 180, 125),
            cell("Protein", 10, 145), cell("8.09", 180, 145),
            cell("S0DIUM", 10, 165), cell("135 mg", 320, 165)
        )
        assertEquals(mapOf("Fat" to 4.0, "Saturated Fat" to 1.5, "Sugars" to 26.5,
            "Added Sugars" to 25.0, "Fibre" to 6.0, "Protein" to 8.0), values)
    }

    @Test
    fun selectsThePerHundredColumnWhenItFollowsAFirstServingColumn() {
        val label = NutritionLabelParser.parseLines(listOf(
            cell("Per serve", 160, 20), cell("Per 100 ml", 290, 20),
            cell("Protein", 10, 40), cell("2.5", 160, 40), cell("5.0", 290, 40),
            cell("Fat", 10, 60), cell("1.0", 160, 60)
        ))
        assertTrue(label.isLiquid)
        assertEquals(5.0, label.nutrients.getValue("Protein").value, 0.001)
        assertFalse(label.nutrients.containsKey("Fat"))
    }
}
