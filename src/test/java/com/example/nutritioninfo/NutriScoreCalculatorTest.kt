package com.example.nutritioninfo

import com.example.nutritioninfo.model.Nutrient
import com.example.nutritioninfo.scoring.AlgorithmVersion
import com.example.nutritioninfo.scoring.FoodCategory
import com.example.nutritioninfo.scoring.NutriScoreCalculator
import com.example.nutritioninfo.scoring.NutriScoreGrade
import com.example.nutritioninfo.scoring.ScoreResult
import com.example.nutritioninfo.scoring.TrafficLightEvaluator
import com.example.nutritioninfo.scoring.TrafficLightLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NutriScoreCalculatorTest {

    @Test
    fun emptyParseReturnsInsufficientDataInsteadOfGradeB() {
        val result = NutriScoreCalculator.calculateFromMap(emptyMap())
        assertTrue(result is ScoreResult.InsufficientData)
        val missing = (result as ScoreResult.InsufficientData).missingNutrients
        assertEquals(
            listOf(Nutrient.ENERGY, Nutrient.SUGARS, Nutrient.SATURATED_FAT, Nutrient.SODIUM),
            missing
        )
    }

    @Test
    fun partialDataReturnsInsufficientDataInsteadOfTreatingMissingAsZero() {
        val result = NutriScoreCalculator.calculate(
            mapOf(
                Nutrient.ENERGY to 120.0,
                Nutrient.SATURATED_FAT to 1.0,
                Nutrient.SODIUM to 100.0
                // Missing SUGARS
            )
        )
        assertTrue(result is ScoreResult.InsufficientData)
        assertEquals(listOf(Nutrient.SUGARS), (result as ScoreResult.InsufficientData).missingNutrients)
    }

    @Test
    fun saturatedFatPointsTableIsStrictlyMonotonicIncludingAboveSixGrams() {
        val expected = listOf(
            0.5 to 0, 1.0 to 0, 1.1 to 1, 2.1 to 2, 3.1 to 3, 4.1 to 4,
            5.1 to 5, 6.0 to 5, 6.1 to 6, 7.1 to 7, 8.1 to 8, 9.1 to 9, 10.1 to 10
        )
        for ((g, pts) in expected) {
            assertEquals("Sat fat $g g", pts, NutriScoreCalculator.saturatedFatPoints(g))
        }
    }

    @Test
    fun proteinCapAppliesWhenNegativePointsAtLeastElevenForGeneralFood() {
        // High-sugar, high-sat-fat, high-protein junk food: N >= 11 should NOT benefit from protein points
        val result = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 500.0,       // ~2092 kJ -> 6 pts
                Nutrient.SUGARS to 30.0,        // 8 pts (2023)
                Nutrient.SATURATED_FAT to 8.5,  // 8 pts
                Nutrient.SODIUM to 500.0,       // 1.25 g salt -> 6 pts
                Nutrient.PROTEIN to 20.0,       // 7 pts -> must be capped!
                Nutrient.FIBRE to 4.5           // 2 pts -> still counts!
            ),
            category = FoodCategory.GENERAL_FOOD,
            version = AlgorithmVersion.V2023
        ) as ScoreResult.Computed

        assertEquals(28, result.negativePoints)
        assertEquals(2, result.positivePoints)
        assertEquals(26, result.score)
        assertEquals(NutriScoreGrade.E, result.grade)
        assertTrue(result.proteinCapped)
    }

    @Test
    fun cheeseIsExemptFromProteinCap() {
        val result = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 350.0,       // ~1464 kJ -> 4 pts
                Nutrient.SUGARS to 0.5,         // 0 pts
                Nutrient.SATURATED_FAT to 15.0, // 10 pts
                Nutrient.SALT to 1.6,           // 7 pts (1.6 is <= 1.6 -> 7)
                Nutrient.PROTEIN to 25.0        // 7 pts (must NOT be capped for cheese)
            ),
            category = FoodCategory.CHEESE,
            version = AlgorithmVersion.V2023
        ) as ScoreResult.Computed

        assertFalse(result.proteinCapped)
        assertEquals(7, result.positivePoints)
    }

    @Test
    fun beveragesUseSeparate2023AlgorithmAndOnlyWaterGetsGradeA() {
        // Low-calorie non-water drink (e.g. unsweetened iced tea / diet drink without sweeteners)
        val nonWater = NutriScoreCalculator.calculateFromMap(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 5.0, "kcal"),
                "Sugars" to NutrientData("Sugars", 0.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 0.0, "g"),
                "Sodium" to NutrientData("Sodium", 5.0, "mg")
            ),
            isLiquid = true
        ) as ScoreResult.Computed

        assertEquals(FoodCategory.BEVERAGE, nonWater.category)
        assertEquals(NutriScoreGrade.B, nonWater.grade)

        // Plain water gets A
        val water = NutriScoreCalculator.calculate(
            values = emptyMap(),
            category = FoodCategory.BEVERAGE,
            isWater = true
        ) as ScoreResult.Computed
        assertEquals(NutriScoreGrade.A, water.grade)

        // Orange juice: 45 kcal (~188 kJ -> 3 pts), 10.3 g sugars -> 9 pts => total 12 -> E (without FVL)
        val juice = NutriScoreCalculator.calculateFromMap(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 45.0, "kcal"),
                "Sugars" to NutrientData("Sugars", 10.3, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 0.0, "g"),
                "Sodium" to NutrientData("Sodium", 5.0, "mg"),
                "Protein" to NutrientData("Protein", 0.7, "g")
            ),
            isLiquid = true
        ) as ScoreResult.Computed
        assertEquals(12, juice.score)
        assertEquals(NutriScoreGrade.E, juice.grade)
    }

    @Test
    fun revised2023HealthyOatsScoresGradeA() {
        // Rolled oats: 407 kcal (1702 kJ -> 5), 1.8g sugar (0), 1.9g sat fat (1), 9.5mg sodium (~0.024g salt -> 0)
        // N = 6 (< 11, so protein counts!). Fibre 10g (5), Protein 12g (4, since >9.6 and <=12.0). P = 9. Score = -3 -> A
        val oats = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 407.0,
                Nutrient.SUGARS to 1.8,
                Nutrient.SATURATED_FAT to 1.9,
                Nutrient.SODIUM to 9.5,
                Nutrient.FIBRE to 10.0,
                Nutrient.PROTEIN to 12.0
            ),
            version = AlgorithmVersion.V2023
        ) as ScoreResult.Computed

        assertEquals(6, oats.negativePoints)
        assertEquals(9, oats.positivePoints)
        assertEquals(-3, oats.score)
        assertEquals(NutriScoreGrade.A, oats.grade)
        assertFalse(oats.proteinCapped)
        assertTrue(oats.excludesFruitVegContent)
    }

    @Test
    fun legacy2017AlgorithmRespectsFvlBypassOfProteinCap() {
        val withoutFvl = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 350.0,
                Nutrient.SUGARS to 20.0,
                Nutrient.SATURATED_FAT to 4.5,
                Nutrient.SODIUM to 200.0,
                Nutrient.PROTEIN to 9.0
            ),
            version = AlgorithmVersion.V2017,
            fruitVegPercent = 0.0
        ) as ScoreResult.Computed
        assertTrue(withoutFvl.proteinCapped)

        val withHighFvl = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 350.0,
                Nutrient.SUGARS to 20.0,
                Nutrient.SATURATED_FAT to 4.5,
                Nutrient.SODIUM to 200.0,
                Nutrient.PROTEIN to 9.0
            ),
            version = AlgorithmVersion.V2017,
            fruitVegPercent = 85.0
        ) as ScoreResult.Computed
        assertFalse(withHighFvl.proteinCapped)
        assertEquals(10, withHighFvl.positivePoints) // 5 FVL + 5 protein
    }

    @Test
    fun trafficLightEvaluatorCoversFoodAndBeverageThresholds() {
        assertEquals(TrafficLightLevel.LOW, TrafficLightEvaluator.evaluate(Nutrient.FAT, 3.0, isLiquid = false))
        assertEquals(TrafficLightLevel.MEDIUM, TrafficLightEvaluator.evaluate(Nutrient.FAT, 10.0, isLiquid = false))
        assertEquals(TrafficLightLevel.HIGH, TrafficLightEvaluator.evaluate(Nutrient.FAT, 20.0, isLiquid = false))

        assertEquals(TrafficLightLevel.LOW, TrafficLightEvaluator.evaluate(Nutrient.SUGARS, 2.0, isLiquid = true))
        assertEquals(TrafficLightLevel.MEDIUM, TrafficLightEvaluator.evaluate(Nutrient.SUGARS, 8.0, isLiquid = true))
        assertEquals(TrafficLightLevel.HIGH, TrafficLightEvaluator.evaluate(Nutrient.SUGARS, 12.0, isLiquid = true))

        assertEquals(TrafficLightLevel.HIGH, TrafficLightEvaluator.evaluate(Nutrient.SODIUM, 700.0, isLiquid = false))
        assertEquals(TrafficLightLevel.LOW, TrafficLightEvaluator.evaluate(Nutrient.SALT, 0.2, isLiquid = false))
    }

    @Test
    fun fatsOilsNutsThresholdsAndGradeForOliveOilVsButter() {
        // Energy from saturates thresholds: >120 -> 1, >240 -> 2, ..., >1200 -> 10
        assertEquals(0, NutriScoreCalculator.fatsOilsEnergyFromSaturatesPoints2023(120.0))
        assertEquals(1, NutriScoreCalculator.fatsOilsEnergyFromSaturatesPoints2023(121.0))
        assertEquals(10, NutriScoreCalculator.fatsOilsEnergyFromSaturatesPoints2023(1201.0))

        // Sat/Total fat ratio thresholds: >=10 -> 1, >=16 -> 2, ..., >=64 -> 10
        assertEquals(0, NutriScoreCalculator.fatsOilsSatFatRatioPoints2023(9.9))
        assertEquals(1, NutriScoreCalculator.fatsOilsSatFatRatioPoints2023(10.0))
        assertEquals(10, NutriScoreCalculator.fatsOilsSatFatRatioPoints2023(64.0))

        // Olive oil: fat=100g, satFat=14g (energySat=518 kJ -> 4 pts, ratio=14% -> 1 pt), sugars=0, salt=0
        // N=5 (<7), FVL=0 => score=5 -> C; with FVL=100% (5 pts) => score=0 -> B
        val oliveOil = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 884.0,
                Nutrient.FAT to 100.0,
                Nutrient.SATURATED_FAT to 14.0,
                Nutrient.SUGARS to 0.0,
                Nutrient.SALT to 0.0
            ),
            category = FoodCategory.FATS_OILS_NUTS,
            fruitVegPercent = 100.0
        ) as ScoreResult.Computed
        assertEquals(5, oliveOil.negativePoints)
        assertEquals(5, oliveOil.positivePoints)
        assertEquals(0, oliveOil.score)
        assertEquals(NutriScoreGrade.B, oliveOil.grade)
        assertFalse(oliveOil.proteinCapped)

        // Butter: fat=81g, satFat=51g (energySat=1887 kJ -> 10 pts, ratio=62.96% -> 9 pts), sugars=0.1, salt=0.03
        // N=19 (>=7, so protein capped) => score=19 -> E
        val butter = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 717.0,
                Nutrient.FAT to 81.0,
                Nutrient.SATURATED_FAT to 51.0,
                Nutrient.SUGARS to 0.1,
                Nutrient.SALT to 0.03,
                Nutrient.PROTEIN to 0.9
            ),
            category = FoodCategory.FATS_OILS_NUTS
        ) as ScoreResult.Computed
        assertEquals(19, butter.negativePoints)
        assertEquals(19, butter.score)
        assertEquals(NutriScoreGrade.E, butter.grade)
    }

    @Test
    fun fatsOilsNutsRequiresTotalFatAndCapsProteinAtSeven() {
        val missingFat = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 600.0,
                Nutrient.SATURATED_FAT to 10.0,
                Nutrient.SUGARS to 2.0,
                Nutrient.SALT to 0.1
            ),
            category = FoodCategory.FATS_OILS_NUTS
        )
        assertTrue(missingFat is ScoreResult.InsufficientData)
        assertTrue((missingFat as ScoreResult.InsufficientData).missingNutrients.contains(Nutrient.FAT))

        // N = 7 -> protein must be capped for FATS_OILS_NUTS
        val capped = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 600.0,
                Nutrient.FAT to 50.0,
                Nutrient.SATURATED_FAT to 12.0, // energySat=444 -> 3 pts, ratio=24% -> 3 pts
                Nutrient.SUGARS to 4.0,         // 1 pt (N=7)
                Nutrient.SALT to 0.0,
                Nutrient.PROTEIN to 20.0        // 7 pts -> must be capped!
            ),
            category = FoodCategory.FATS_OILS_NUTS
        ) as ScoreResult.Computed
        assertEquals(7, capped.negativePoints)
        assertTrue(capped.proteinCapped)
        assertEquals(0, capped.positivePoints)
    }

    @Test
    fun redMeatCapsProteinPointsAtTwoIn2023GeneralFood() {
        val regular = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 200.0,       // ~837 kJ -> 2 pts
                Nutrient.SUGARS to 0.0,
                Nutrient.SATURATED_FAT to 2.5,  // 2 pts
                Nutrient.SALT to 0.1,
                Nutrient.PROTEIN to 22.0        // 7 pts
            ),
            category = FoodCategory.GENERAL_FOOD,
            isRedMeat = false
        ) as ScoreResult.Computed
        assertEquals(7, regular.positivePoints)

        val redMeat = NutriScoreCalculator.calculate(
            values = mapOf(
                Nutrient.ENERGY to 200.0,
                Nutrient.SUGARS to 0.0,
                Nutrient.SATURATED_FAT to 2.5,
                Nutrient.SALT to 0.1,
                Nutrient.PROTEIN to 22.0        // capped at 2 pts for red meat!
            ),
            category = FoodCategory.GENERAL_FOOD,
            isRedMeat = true
        ) as ScoreResult.Computed
        assertEquals(2, redMeat.positivePoints)
    }
}
