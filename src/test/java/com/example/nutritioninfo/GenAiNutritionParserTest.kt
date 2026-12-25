package com.example.nutritioninfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GenAiNutritionParserTest {
    @Test
    fun parsesValidJsonWrappedInMarkdownFences() {
        val raw = """
            ```json
            {
              "Energy": 479,
              "Protein": 8.6,
              "Carbohydrate": "68.4 g",
              "Sugars": 0.5,
              "Fat": 21,
              "Sodium": 396,
              "UnknownKey": 99
            }
            ```
        """.trimIndent()

        val parsed = GenAiNutritionParser.parseJsonResponse(raw)
        assertEquals(setOf("Energy", "Protein", "Carbohydrate", "Sugars", "Fat", "Sodium"), parsed.keys)
        assertEquals(479.0, parsed.getValue("Energy").value, 0.001)
        assertEquals("kcal", parsed.getValue("Energy").unit)
        assertEquals(68.4, parsed.getValue("Carbohydrate").value, 0.001)
        assertEquals("mg", parsed.getValue("Sodium").unit)
    }

    @Test
    fun rejectsMalformedOrOutOfRangeValues() {
        val raw = """{"Fat": 150, "Protein": -2, "Sodium": 500}"""
        val parsed = GenAiNutritionParser.parseJsonResponse(raw)
        assertEquals(setOf("Sodium"), parsed.keys)
        assertTrue(GenAiNutritionParser.parseJsonResponse("not json at all").isEmpty())
    }
}
