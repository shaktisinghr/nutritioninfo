package com.example.nutritioninfo

import com.example.nutritioninfo.scoring.PlausibilityScorer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlausibilityScorerTest {

    @Test
    fun validConsistentLabelHasZeroViolationsAndHighPlausibility() {
        val label = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 483.0, "kcal"),
                "Fat" to NutrientData("Fat", 19.6, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 9.7, "g"),
                "Trans Fat" to NutrientData("Trans Fat", 0.1, "g"),
                "Carbohydrate" to NutrientData("Carbohydrate", 71.9, "g"),
                "Sugars" to NutrientData("Sugars", 38.9, "g"),
                "Added Sugars" to NutrientData("Added Sugars", 38.5, "g"),
                "Protein" to NutrientData("Protein", 5.2, "g"),
                "Sodium" to NutrientData("Sodium", 420.0, "mg")
            ),
            isLiquid = false
        )

        val report = PlausibilityScorer.evaluate(label)
        assertEquals(0, report.totalViolations)
        assertEquals(0, report.missingScoreInputs)
        assertFalse(report.isLowPlausibility)
    }

    @Test
    fun detectsHierarchyMassBalanceAndAtwaterViolations() {
        val broken = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 50.0, "kcal"),       // way off Atwater
                "Fat" to NutrientData("Fat", 40.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 55.0, "g"), // > Fat!
                "Carbohydrate" to NutrientData("Carbohydrate", 80.0, "g"),   // mass > 104g!
                "Sugars" to NutrientData("Sugars", 90.0, "g"),               // > Carb!
                "Protein" to NutrientData("Protein", 10.0, "g"),
                "Sodium" to NutrientData("Sodium", 200.0, "mg")
            ),
            isLiquid = false
        )

        val report = PlausibilityScorer.evaluate(broken)
        assertEquals(2, report.hierarchyViolations)
        assertTrue(report.massBalanceViolation)
        assertTrue(report.energyMismatch)
        assertTrue(report.isLowPlausibility)
    }

    @Test
    fun choosesConsistentCandidateOverBrokenCandidate() {
        val broken = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 500.0, "kcal"),
                "Fat" to NutrientData("Fat", 20.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 97.0, "g"),
                "Carbohydrate" to NutrientData("Carbohydrate", 70.0, "g"),
                "Sugars" to NutrientData("Sugars", 38.0, "g"),
                "Protein" to NutrientData("Protein", 5.0, "g"),
                "Sodium" to NutrientData("Sodium", 400.0, "mg")
            ),
            isLiquid = false
        )
        val clean = broken.copy(
            nutrients = broken.nutrients + ("Saturated Fat" to NutrientData("Saturated Fat", 9.7, "g"))
        )

        assertEquals(clean, PlausibilityScorer.chooseBetter(broken, clean))
    }
}
