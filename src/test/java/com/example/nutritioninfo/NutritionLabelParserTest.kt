package com.example.nutritioninfo

import com.example.nutritioninfo.model.LabelBasis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class NutritionLabelParserTest {
    private fun cell(text: String, x: Int, y: Int, height: Int = 15, angle: Float = 0f) =
        LabelLine(text, x, x + text.length * 6, y, height, angle = angle)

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
        assertEquals(LabelBasis.PER_100ML, label.basis)
        assertEquals(5.0, label.nutrients.getValue("Protein").value, 0.001)
        assertFalse(label.nutrients.containsKey("Fat"))
    }

    @Test
    fun parsesDottedLeadersMergedHeadersZeroNineAndSplitCells() {
        val dotted = parse(
            cell("(Per 100 g)", 180, 10),
            cell("Energy...", 10, 40), cell(".483 kcal", 180, 40),
            cell("Total Fat........ .19.6 g", 10, 60),
            cell("Trans Fat.. ..0.:1g", 10, 80),
            cell("Added Sugars", 10, 100), cell("09", 180, 100)
        )
        assertEquals(
            mapOf("Energy" to 483.0, "Fat" to 19.6, "Trans Fat" to 0.1, "Added Sugars" to 0.0),
            dotted
        )

        val mergedHeader = parse(
            cell("Per Serve: 162.75 g", 10, 5),
            LabelLine("Nutrition Information |Per 1009Per Servel", 10, 420, 25, 16),
            cell("Energy (kcal)", 10, 50), cell("350", 260, 50), cell("45", 370, 50),
            cell("Sodium (mg)", 10, 75), cell("3961", 260, 75), cell("505", 370, 75)
        )
        assertEquals(mapOf("Energy" to 350.0, "Sodium" to 3961.0), mergedHeader)

        val splitCell = parse(
            cell("Per 100 g", 200, 10),
            cell("Total Fat", 10, 40), cell("33.2 g", 200, 40),
            cell("14.9 g", 200, 62),
            cell("Saturated Fat", 10, 78), cell("OR", 200, 78),
            cell("7.6 g", 200, 94),
            cell("Trans Fat", 10, 118), cell("0.1 g", 200, 118)
        )
        assertEquals(
            mapOf("Fat" to 33.2, "Saturated Fat" to 14.9, "Trans Fat" to 0.1),
            splitCell
        )

        val oneDecimalMisreadG = parse(
            cell("Per 100 g", 180, 10),
            cell("Total Fat", 10, 40), cell("19.6 g", 180, 40),
            cell("Saturated FattyAcids", 10, 60), cell("9.7 g", 180, 60),
            cell("Trans FattyAcids", 10, 80), cell("0.19", 180, 80),
            cell("Protein", 10, 100), cell("5.49", 180, 100)
        )
        assertEquals(
            mapOf("Fat" to 19.6, "Saturated Fat" to 9.7, "Trans Fat" to 0.1, "Protein" to 5.4),
            oneDecimalMisreadG
        )
    }

    @Test
    fun deskewsRotatedRowsUsingLineAngle() {
        // Rotate a wide table by 5 degrees so without deskewing, the value column drops onto the next row.
        val angleDeg = 5.0
        val rad = Math.toRadians(angleDeg)
        fun rotatedCell(text: String, x: Int, y: Int): LabelLine {
            val rx = (x * cos(rad) - y * sin(rad)).toInt()
            val ry = (x * sin(rad) + y * cos(rad)).toInt()
            return LabelLine(text, rx, rx + text.length * 6, ry, 14, angle = angleDeg.toFloat())
        }

        val values = parse(
            rotatedCell("Per 100 g", 350, 20),
            rotatedCell("Energy", 10, 45), rotatedCell("450 kcal", 350, 45),
            rotatedCell("Fat", 10, 68), rotatedCell("20.0 g", 350, 68),
            rotatedCell("Protein", 10, 91), rotatedCell("8.5 g", 350, 91)
        )
        assertEquals(mapOf("Energy" to 450.0, "Fat" to 20.0, "Protein" to 8.5), values)
    }

    @Test
    fun tableParserWinsWhenStrayParagraphLineYieldsFewerNutrients() {
        // A table that also contains one line mentioning two nutrients with values, which previously
        // caused ParagraphNutritionParser to hijack the entire parse and drop all other table rows.
        val label = NutritionLabelParser.parseLines(
            listOf(
                cell("Per 100 g", 200, 10),
                cell("Energy", 10, 35), cell("480 kcal", 200, 35),
                cell("Total Fat", 10, 55), cell("20.0 g", 200, 55),
                cell("Saturated Fat", 10, 75), cell("9.0 g", 200, 75),
                cell("Carbohydrate", 10, 95), cell("68.0 g", 200, 95),
                cell("Sugars", 10, 115), cell("15.0 g", 200, 115),
                cell("Sodium", 10, 135), cell("300 mg", 200, 135),
                cell("Note: protein 7 g and fibre 5 g", 10, 165)
            )
        )
        assertEquals(480.0, label.nutrients.getValue("Energy").value, 0.001)
        assertEquals(20.0, label.nutrients.getValue("Fat").value, 0.001)
        assertEquals(300.0, label.nutrients.getValue("Sodium").value, 0.001)
    }

    @Test
    fun reportsPerServingScaledBasisWhenScaledFromServingColumn() {
        val label = NutritionLabelParser.parseLines(
            listOf(
                cell("Serving size: 25 g", 10, 10),
                cell("Per serving", 180, 30),
                cell("Energy", 10, 55), cell("125 kcal", 180, 55),
                cell("Protein", 10, 75), cell("2.5 g", 180, 75)
            )
        )
        assertEquals(LabelBasis.PER_SERVING_SCALED, label.basis)
        assertEquals(25.0, label.servingSizeGrams!!, 0.001)
        assertEquals(500.0, label.nutrients.getValue("Energy").value, 0.001)
        assertEquals(10.0, label.nutrients.getValue("Protein").value, 0.001)
    }

    @Test
    fun ocrGlitchPatternDoesNotFalsePositiveOnNumbersEndingInNineWithUnits() {
        assertFalse(NutritionLabelOcr.ocrGlitchPattern.containsMatchIn("total sugars 19 g"))
        assertFalse(NutritionLabelOcr.ocrGlitchPattern.containsMatchIn("energy 39 kcal"))
        assertFalse(NutritionLabelOcr.ocrGlitchPattern.containsMatchIn("copyright 2019 brand"))
        assertTrue(NutritionLabelOcr.ocrGlitchPattern.containsMatchIn("added sugars 09"))
        assertTrue(NutritionLabelOcr.ocrGlitchPattern.containsMatchIn("trans fat 0.19"))
        assertTrue(NutritionLabelOcr.ocrGlitchPattern.containsMatchIn("carbohydrate 589"))
    }

    @Test
    fun prioritizesTableRoiOverMarketingCalloutsAndIgnoresIngredientsLines() {
        val values = parse(
            cell("0 g trans per pack!", 10, 5),
            cell("Per 100 g", 200, 40),
            cell("Energy", 10, 65), cell("480 kcal", 200, 65),
            cell("Total Fat", 10, 85), cell("20.0 g", 200, 85),
            cell("Trans Fat", 10, 105), cell("0.2 g", 200, 105),
            cell("Carbohydrate", 10, 125), cell("65.0 g", 200, 125),
            cell("Ingredients: potato, palm oil, salt 2 g, sugar 1 g", 10, 180)
        )
        assertEquals(0.2, values["Trans Fat"]!!, 0.001)
        assertFalse("Ingredients prose line must not populate Salt", values.containsKey("Salt"))
    }

    @Test
    fun parsesDevanagariNutritionTable() {
        val values = parse(
            cell("Per 100 g", 200, 10),
            cell("ऊर्जा", 10, 35), cell("420 kcal", 200, 35),
            cell("कुल वसा", 10, 55), cell("15.0 g", 200, 55),
            cell("संतृप्त वसा", 10, 75), cell("6.0 g", 200, 75),
            cell("कार्बोहाइड्रेट", 10, 95), cell("62.0 g", 200, 95),
            cell("शर्करा", 10, 115), cell("12.0 g", 200, 115),
            cell("प्रोटीन", 10, 135), cell("8.0 g", 200, 135),
            cell("सोडियम", 10, 155), cell("300 mg", 200, 155)
        )
        assertEquals(
            mapOf(
                "Energy" to 420.0,
                "Fat" to 15.0,
                "Saturated Fat" to 6.0,
                "Carbohydrate" to 62.0,
                "Sugars" to 12.0,
                "Protein" to 8.0,
                "Sodium" to 300.0
            ),
            values
        )
    }
}
