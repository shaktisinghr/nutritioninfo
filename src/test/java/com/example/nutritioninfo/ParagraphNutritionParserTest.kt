package com.example.nutritioninfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ParagraphNutritionParserTest {
    @Test
    fun parsesLabelFourParagraph() {
        val text = """
            NUTRITIONAL INFORMATION (APPROX. VALUES): PER 100 g
            (% RDA PER SERVE - 11.5 g): ENERGY 507 kcal (2.9%), PROTEIN
            7.3 g, CARBOHYDRATE 61.1 g, TOTAL SUGARS 35.7 g, ADDED SUGARS
            33.9 g (7.8%), TOTAL FAT 27.3 g (4.6%), TRANS FAT (OTHER THAN
            NATURALLY OCCURRING TRANS FAT) 0.1 g (0.5%), SATURATED FAT
            12.7 g (6.8%), CHOLESTEROL 0.3 mg, SODIUM 181.5 mg (1.0%).
            APPROX. NO. OF SERVES PER PACK - 6
        """.trimIndent()

        val values = ParagraphNutritionParser.parse(text, nutrientKeywords)!!
        val expected = mapOf(
            "Energy" to 507.0, "Protein" to 7.3, "Carbohydrate" to 61.1,
            "Sugars" to 35.7, "Added Sugars" to 33.9, "Fat" to 27.3,
            "Trans Fat" to 0.1, "Saturated Fat" to 12.7, "Sodium" to 181.5
        )
        assertEquals(expected.keys, values.keys)
        expected.forEach { (name, value) -> assertEquals(value, values.getValue(name).value, 0.001) }
    }

    @Test
    fun doesNotBorrowTheNextNutrientsValue() {
        val text = "Per 100 g\nProtein, cholesterol 0.3 mg, sugars 4 g, sodium 0.2 g"
        val values = ParagraphNutritionParser.parse(text, nutrientKeywords)!!
        assertFalse(values.containsKey("Protein"))
        assertEquals(4.0, values.getValue("Sugars").value, 0.001)
        assertEquals(200.0, values.getValue("Sodium").value, 0.001)
    }

    @Test
    fun leavesTablesAndPerServingParagraphsToExistingParser() {
        assertNull(ParagraphNutritionParser.parse("Per 100 g\nEnergy 558 kcal\nProtein 6.4 g", nutrientKeywords))
        assertNull(ParagraphNutritionParser.parse("Per serving\nEnergy 507 kcal, protein 7.3 g", nutrientKeywords))
    }
}
