package com.example.nutritioninfo

import com.example.nutritioninfo.model.NutrientSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(NutrientSource.AI_SUGGESTED, parsed.getValue("Energy").source)
        assertEquals(68.4, parsed.getValue("Carbohydrate").value, 0.001)
        assertEquals("mg", parsed.getValue("Sodium").unit)
    }

    @Test
    fun rejectsMalformedOrOutOfRangeValues() {
        val raw = """{"Fat": 150, "Protein": -2, "Sodium": 500, "Energy": 1200}"""
        val parsed = GenAiNutritionParser.parseJsonResponse(raw)
        assertEquals(setOf("Sodium"), parsed.keys)
        assertTrue(GenAiNutritionParser.parseJsonResponse("not json at all").isEmpty())
    }

    @Test
    fun groundingAcceptsDirectNumbersAndUnitConversionsButRejectsHallucinations() {
        val ocrText = "Per 100g: Energy 2004 kJ, Fat 21.0 g, Saturated Fat 10.2 g, Salt 1.0 g"
        val tokens = GenAiNutritionParser.extractNumberTokens(ocrText)

        // Direct token match
        assertTrue(GenAiNutritionParser.isGroundedInOcr("Fat", 21.0, tokens))
        assertTrue(GenAiNutritionParser.isGroundedInOcr("Saturated Fat", 10.2, tokens))
        // kJ -> kcal conversion (2004 / 4.184 = 478.96 kcal)
        assertTrue(GenAiNutritionParser.isGroundedInOcr("Energy", 479.0, tokens))
        // Salt (1.0 g) -> Sodium (400 mg)
        assertTrue(GenAiNutritionParser.isGroundedInOcr("Sodium", 400.0, tokens))
        // Hallucinated number not anywhere in OCR text
        assertFalse(GenAiNutritionParser.isGroundedInOcr("Sugars", 14.5, tokens))
    }

    @Test
    fun mergeGroundedAcceptsGroundedConsistentValuesAndRejectsHallucinationsOrViolations() {
        val ocrText = "Per 100g Energy 480 kcal Fat 20.0 g Saturated Fat 9.5 g Sugars 12.0 g Sodium 350 mg"
        val base = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 480.0, "kcal"),
                "Fat" to NutrientData("Fat", 20.0, "g")
            ),
            isLiquid = false
        )
        val aiCandidates = mapOf(
            "Sugars" to NutrientData("Sugars", 12.0, "g", NutrientSource.AI_SUGGESTED),
            "Sodium" to NutrientData("Sodium", 350.0, "mg", NutrientSource.AI_SUGGESTED),
            "Protein" to NutrientData("Protein", 18.0, "g", NutrientSource.AI_SUGGESTED), // hallucinated!
            "Saturated Fat" to NutrientData("Saturated Fat", 9.5, "g", NutrientSource.AI_SUGGESTED)
        )

        val merged = GenAiNutritionParser.mergeGrounded(ocrText, base, aiCandidates)
        assertTrue(merged.nutrients.containsKey("Sugars"))
        assertTrue(merged.nutrients.containsKey("Sodium"))
        assertTrue(merged.nutrients.containsKey("Saturated Fat"))
        assertFalse("Hallucinated value must not be accepted", merged.nutrients.containsKey("Protein"))
        assertEquals(NutrientSource.AI_SUGGESTED, merged.nutrients.getValue("Sugars").source)
        assertEquals(NutrientSource.OCR_TABLE, merged.nutrients.getValue("Energy").source)
    }

    @Test
    fun shouldInvokeTriggersOnMissingScoreInputsEvenWithFourPlusNutrients() {
        // 5 nutrients parsed, but missing Sodium/Salt (needed for Nutri-Score)
        val missingSodium = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 400.0, "kcal"),
                "Fat" to NutrientData("Fat", 10.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 2.0, "g"),
                "Carbohydrate" to NutrientData("Carbohydrate", 65.0, "g"),
                "Sugars" to NutrientData("Sugars", 10.0, "g")
            ),
            isLiquid = false
        )
        assertTrue(GenAiNutritionParser.shouldInvoke(missingSodium))

        val complete = missingSodium.copy(
            nutrients = missingSodium.nutrients + (
                "Sodium" to NutrientData("Sodium", 200.0, "mg")
            ) + (
                "Protein" to NutrientData("Protein", 10.0, "g")
            )
        )
        assertFalse(GenAiNutritionParser.shouldInvoke(complete))
    }
}
