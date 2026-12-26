package com.example.nutritioninfo.scoring

import com.example.nutritioninfo.NutrientData
import com.example.nutritioninfo.model.Nutrient

enum class NutriScoreGrade(val letter: String) {
    A("A"),
    B("B"),
    C("C"),
    D("D"),
    E("E")
}

enum class FoodCategory {
    GENERAL_FOOD,
    BEVERAGE,
    CHEESE,
    FATS_OILS_NUTS
}

enum class AlgorithmVersion {
    V2023,
    V2017
}

data class ScoreComponent(
    val label: String,
    val points: Int,
    val isNegative: Boolean,
    val excludedByProteinCap: Boolean = false
)

sealed interface ScoreResult {
    data class Computed(
        val grade: NutriScoreGrade,
        val score: Int,
        val negativePoints: Int,
        val positivePoints: Int,
        val category: FoodCategory,
        val version: AlgorithmVersion,
        val proteinCapped: Boolean,
        val breakdown: List<ScoreComponent>,
        val excludesFruitVegContent: Boolean
    ) : ScoreResult

    data class InsufficientData(
        val missingNutrients: List<Nutrient>
    ) : ScoreResult
}

/**
 * Pure-Kotlin Nutri-Score calculator supporting the revised 2023 algorithm (default)
 * as well as the original 2017 algorithm, for general foods, beverages, and cheese.
 *
 * Unlike earlier code, this calculator never treats missing mandatory nutrients as zero
 * (avoiding false "B" grades on empty or partial parses).
 */
object NutriScoreCalculator {

    private const val KCAL_TO_KJ = 4.184
    private const val SODIUM_MG_TO_SALT_G = 2.5 / 1000.0
    private const val SALT_G_TO_SODIUM_MG = 400.0

    fun calculateFromMap(
        nutrients: Map<String, NutrientData>,
        isLiquid: Boolean = false,
        categoryOverride: FoodCategory? = null,
        version: AlgorithmVersion = AlgorithmVersion.V2023,
        fruitVegPercent: Double? = null,
        isWater: Boolean = false,
        hasNonNutritiveSweeteners: Boolean = false,
        isRedMeat: Boolean = false
    ): ScoreResult {
        val typed = buildMap {
            for ((name, data) in nutrients) {
                val nutrient = Nutrient.fromDisplayName(name) ?: continue
                put(nutrient, data.value)
            }
        }
        return calculate(
            values = typed,
            category = categoryOverride ?: if (isLiquid) FoodCategory.BEVERAGE else FoodCategory.GENERAL_FOOD,
            version = version,
            fruitVegPercent = fruitVegPercent,
            isWater = isWater,
            hasNonNutritiveSweeteners = hasNonNutritiveSweeteners,
            isRedMeat = isRedMeat
        )
    }

    fun calculate(
        values: Map<Nutrient, Double>,
        category: FoodCategory = FoodCategory.GENERAL_FOOD,
        version: AlgorithmVersion = AlgorithmVersion.V2023,
        fruitVegPercent: Double? = null,
        isWater: Boolean = false,
        hasNonNutritiveSweeteners: Boolean = false,
        isRedMeat: Boolean = false
    ): ScoreResult {
        if (category == FoodCategory.BEVERAGE && isWater) {
            return ScoreResult.Computed(
                grade = NutriScoreGrade.A,
                score = 0,
                negativePoints = 0,
                positivePoints = 0,
                category = category,
                version = version,
                proteinCapped = false,
                breakdown = emptyList(),
                excludesFruitVegContent = false
            )
        }

        val missing = buildList {
            if (Nutrient.ENERGY !in values) add(Nutrient.ENERGY)
            if (Nutrient.SUGARS !in values) add(Nutrient.SUGARS)
            if (category == FoodCategory.FATS_OILS_NUTS && Nutrient.FAT !in values) add(Nutrient.FAT)
            if (Nutrient.SATURATED_FAT !in values) add(Nutrient.SATURATED_FAT)
            if (Nutrient.SODIUM !in values && Nutrient.SALT !in values) add(Nutrient.SODIUM)
        }
        if (missing.isNotEmpty()) {
            return ScoreResult.InsufficientData(missing)
        }

        val energyKj = values.getValue(Nutrient.ENERGY) * KCAL_TO_KJ
        val totalFatG = values[Nutrient.FAT] ?: 0.0
        val sugarsG = values.getValue(Nutrient.SUGARS)
        val satFatG = values.getValue(Nutrient.SATURATED_FAT)
        val saltG = values[Nutrient.SALT] ?: (values.getValue(Nutrient.SODIUM) * SODIUM_MG_TO_SALT_G)
        val sodiumMg = values[Nutrient.SODIUM] ?: (values.getValue(Nutrient.SALT) * SALT_G_TO_SODIUM_MG)
        val fibreG = values[Nutrient.FIBRE] ?: 0.0
        val proteinG = values[Nutrient.PROTEIN] ?: 0.0
        val fvlPct = fruitVegPercent ?: 0.0

        return when (version) {
            AlgorithmVersion.V2023 -> compute2023(
                category = category,
                energyKj = energyKj,
                totalFatG = totalFatG,
                sugarsG = sugarsG,
                satFatG = satFatG,
                saltG = saltG,
                fibreG = fibreG,
                proteinG = proteinG,
                fvlPct = fvlPct,
                excludesFruitVeg = fruitVegPercent == null,
                hasNonNutritiveSweeteners = hasNonNutritiveSweeteners,
                isRedMeat = isRedMeat
            )
            AlgorithmVersion.V2017 -> compute2017(
                category = category,
                energyKj = energyKj,
                sugarsG = sugarsG,
                satFatG = satFatG,
                sodiumMg = sodiumMg,
                fibreG = fibreG,
                proteinG = proteinG,
                fvlPct = fvlPct,
                excludesFruitVeg = fruitVegPercent == null
            )
        }
    }

    private fun compute2023(
        category: FoodCategory,
        energyKj: Double,
        totalFatG: Double,
        sugarsG: Double,
        satFatG: Double,
        saltG: Double,
        fibreG: Double,
        proteinG: Double,
        fvlPct: Double,
        excludesFruitVeg: Boolean,
        hasNonNutritiveSweeteners: Boolean,
        isRedMeat: Boolean
    ): ScoreResult.Computed {
        val isBeverage = category == FoodCategory.BEVERAGE
        val isFatsOils = category == FoodCategory.FATS_OILS_NUTS

        val energySatKj = satFatG * 37.0
        val satFatRatioPct = if (totalFatG > 0.0) (satFatG / totalFatG) * 100.0 else 0.0

        val energyPts = if (isBeverage) beverageEnergyPoints2023(energyKj) else foodEnergyPoints(energyKj)
        val energySatPts = if (isFatsOils) fatsOilsEnergyFromSaturatesPoints2023(energySatKj) else 0
        val satFatRatioPts = if (isFatsOils) fatsOilsSatFatRatioPoints2023(satFatRatioPct) else 0
        val sugarPts = if (isBeverage) beverageSugarPoints2023(sugarsG) else foodSugarPoints2023(sugarsG)
        val satFatPts = if (isFatsOils) 0 else saturatedFatPoints(satFatG)
        val saltPts = saltPoints2023(saltG)
        val sweetenerPts = if (isBeverage && hasNonNutritiveSweeteners) 4 else 0

        val negativePoints = if (isFatsOils) {
            energySatPts + satFatRatioPts + sugarPts + saltPts
        } else {
            energyPts + sugarPts + satFatPts + saltPts + sweetenerPts
        }

        val fibrePts = fibrePoints2023(fibreG)
        val rawProteinPts = if (isBeverage) beverageProteinPoints2023(proteinG) else foodProteinPoints2023(proteinG)
        val proteinPts = if (category == FoodCategory.GENERAL_FOOD && isRedMeat) {
            minOf(rawProteinPts, 2)
        } else {
            rawProteinPts
        }
        val fvlPts = if (isBeverage) beverageFvlPoints2023(fvlPct) else foodFvlPoints(fvlPct)

        // 2023 protein caps: excluded when N >= 11 for general foods, or N >= 7 for fats/oils/nuts.
        val proteinCapThreshold = when (category) {
            FoodCategory.GENERAL_FOOD -> 11
            FoodCategory.FATS_OILS_NUTS -> 7
            FoodCategory.CHEESE, FoodCategory.BEVERAGE -> Int.MAX_VALUE
        }
        val proteinCapped = negativePoints >= proteinCapThreshold && proteinPts > 0
        val effectiveProteinPts = if (negativePoints >= proteinCapThreshold) 0 else proteinPts
        val positivePoints = fibrePts + effectiveProteinPts + fvlPts
        val totalScore = negativePoints - positivePoints

        val grade = when (category) {
            FoodCategory.BEVERAGE -> {
                // Only water can be grade A in the 2023 beverage algorithm.
                when {
                    totalScore <= 2 -> NutriScoreGrade.B
                    totalScore <= 6 -> NutriScoreGrade.C
                    totalScore <= 9 -> NutriScoreGrade.D
                    else -> NutriScoreGrade.E
                }
            }
            FoodCategory.FATS_OILS_NUTS -> {
                when {
                    totalScore <= -6 -> NutriScoreGrade.A
                    totalScore <= 2 -> NutriScoreGrade.B
                    totalScore <= 10 -> NutriScoreGrade.C
                    totalScore <= 18 -> NutriScoreGrade.D
                    else -> NutriScoreGrade.E
                }
            }
            FoodCategory.GENERAL_FOOD, FoodCategory.CHEESE -> {
                when {
                    totalScore <= 0 -> NutriScoreGrade.A
                    totalScore <= 2 -> NutriScoreGrade.B
                    totalScore <= 10 -> NutriScoreGrade.C
                    totalScore <= 18 -> NutriScoreGrade.D
                    else -> NutriScoreGrade.E
                }
            }
        }

        val breakdown = buildList {
            if (isFatsOils) {
                if (energySatPts > 0) add(ScoreComponent("Energy (Sat.)", energySatPts, isNegative = true))
                if (satFatRatioPts > 0) add(ScoreComponent("Sat./Fat Ratio", satFatRatioPts, isNegative = true))
            } else {
                if (energyPts > 0) add(ScoreComponent("Energy", energyPts, isNegative = true))
            }
            if (sugarPts > 0) add(ScoreComponent("Sugars", sugarPts, isNegative = true))
            if (!isFatsOils && satFatPts > 0) add(ScoreComponent("Sat. Fat", satFatPts, isNegative = true))
            if (saltPts > 0) add(ScoreComponent("Salt", saltPts, isNegative = true))
            if (sweetenerPts > 0) add(ScoreComponent("Sweeteners", sweetenerPts, isNegative = true))
            if (fibrePts > 0) add(ScoreComponent("Fibre", -fibrePts, isNegative = false))
            if (proteinPts > 0) {
                add(
                    ScoreComponent(
                        label = "Protein",
                        points = if (proteinCapped) 0 else -proteinPts,
                        isNegative = false,
                        excludedByProteinCap = proteinCapped
                    )
                )
            }
            if (fvlPts > 0) add(ScoreComponent("Fruit/Veg", -fvlPts, isNegative = false))
        }

        return ScoreResult.Computed(
            grade = grade,
            score = totalScore,
            negativePoints = negativePoints,
            positivePoints = positivePoints,
            category = category,
            version = AlgorithmVersion.V2023,
            proteinCapped = proteinCapped,
            breakdown = breakdown,
            excludesFruitVegContent = excludesFruitVeg
        )
    }

    private fun compute2017(
        category: FoodCategory,
        energyKj: Double,
        sugarsG: Double,
        satFatG: Double,
        sodiumMg: Double,
        fibreG: Double,
        proteinG: Double,
        fvlPct: Double,
        excludesFruitVeg: Boolean
    ): ScoreResult.Computed {
        val isBeverage = category == FoodCategory.BEVERAGE
        val energyPts = if (isBeverage) beverageEnergyPoints2017(energyKj) else foodEnergyPoints(energyKj)
        val sugarPts = if (isBeverage) beverageSugarPoints2017(sugarsG) else foodSugarPoints2017(sugarsG)
        val satFatPts = saturatedFatPoints(satFatG)
        val sodiumPts = sodiumPoints2017(sodiumMg)
        val negativePoints = energyPts + sugarPts + satFatPts + sodiumPts

        val fibrePts = fibrePoints2017(fibreG)
        val proteinPts = proteinPoints2017(proteinG)
        val fvlPts = if (isBeverage) beverageFvlPoints2017(fvlPct) else foodFvlPoints(fvlPct)

        // 2017 protein cap: excluded when N >= 11 unless FVL == 5 or category is cheese.
        val capApplies = category != FoodCategory.CHEESE && negativePoints >= 11 && fvlPts < 5
        val proteinCapped = capApplies && proteinPts > 0
        val effectiveProteinPts = if (capApplies) 0 else proteinPts
        val positivePoints = fibrePts + effectiveProteinPts + fvlPts
        val totalScore = negativePoints - positivePoints

        val grade = if (isBeverage) {
            when {
                totalScore <= 1 -> NutriScoreGrade.B
                totalScore <= 5 -> NutriScoreGrade.C
                totalScore <= 9 -> NutriScoreGrade.D
                else -> NutriScoreGrade.E
            }
        } else {
            when {
                totalScore <= -1 -> NutriScoreGrade.A
                totalScore <= 2 -> NutriScoreGrade.B
                totalScore <= 10 -> NutriScoreGrade.C
                totalScore <= 18 -> NutriScoreGrade.D
                else -> NutriScoreGrade.E
            }
        }

        val breakdown = buildList {
            if (energyPts > 0) add(ScoreComponent("Energy", energyPts, isNegative = true))
            if (sugarPts > 0) add(ScoreComponent("Sugars", sugarPts, isNegative = true))
            if (satFatPts > 0) add(ScoreComponent("Sat. Fat", satFatPts, isNegative = true))
            if (sodiumPts > 0) add(ScoreComponent("Sodium", sodiumPts, isNegative = true))
            if (fibrePts > 0) add(ScoreComponent("Fibre", -fibrePts, isNegative = false))
            if (proteinPts > 0) {
                add(
                    ScoreComponent(
                        label = "Protein",
                        points = if (proteinCapped) 0 else -proteinPts,
                        isNegative = false,
                        excludedByProteinCap = proteinCapped
                    )
                )
            }
            if (fvlPts > 0) add(ScoreComponent("Fruit/Veg", -fvlPts, isNegative = false))
        }

        return ScoreResult.Computed(
            grade = grade,
            score = totalScore,
            negativePoints = negativePoints,
            positivePoints = positivePoints,
            category = category,
            version = AlgorithmVersion.V2017,
            proteinCapped = proteinCapped,
            breakdown = breakdown,
            excludesFruitVegContent = excludesFruitVeg
        )
    }

    // --- Shared & 2023 food point tables ---

    internal fun foodEnergyPoints(kj: Double): Int = thresholdPoints(
        kj,
        doubleArrayOf(335.0, 670.0, 1005.0, 1340.0, 1675.0, 2010.0, 2345.0, 2680.0, 3015.0, 3350.0)
    )

    internal fun saturatedFatPoints(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0)
    )

    internal fun foodSugarPoints2023(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(3.4, 6.8, 10.0, 14.0, 17.0, 20.0, 24.0, 27.0, 31.0, 34.0, 37.0, 41.0, 44.0, 48.0, 51.0)
    )

    internal fun saltPoints2023(saltG: Double): Int = thresholdPoints(
        saltG,
        doubleArrayOf(
            0.2, 0.4, 0.6, 0.8, 1.0, 1.2, 1.4, 1.6, 1.8, 2.0,
            2.2, 2.4, 2.6, 2.8, 3.0, 3.2, 3.4, 3.6, 3.8, 4.0
        )
    )

    internal fun fibrePoints2023(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(3.0, 4.1, 5.2, 6.3, 7.4)
    )

    internal fun foodProteinPoints2023(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(2.4, 4.8, 7.2, 9.6, 12.0, 14.0, 17.0)
    )

    internal fun foodFvlPoints(pct: Double): Int = when {
        pct > 80.0 -> 5
        pct > 60.0 -> 2
        pct > 40.0 -> 1
        else -> 0
    }

    // --- 2023 fats, oils, nuts & seeds point tables ---

    internal fun fatsOilsEnergyFromSaturatesPoints2023(kj: Double): Int = thresholdPoints(
        kj,
        doubleArrayOf(120.0, 240.0, 360.0, 480.0, 600.0, 720.0, 840.0, 960.0, 1080.0, 1200.0)
    )

    internal fun fatsOilsSatFatRatioPoints2023(ratioPct: Double): Int {
        val thresholds = doubleArrayOf(10.0, 16.0, 22.0, 28.0, 34.0, 40.0, 46.0, 52.0, 58.0, 64.0)
        var pts = 0
        for (t in thresholds) {
            if (ratioPct >= t) pts++ else break
        }
        return pts
    }

    // --- 2023 beverage point tables ---

    internal fun beverageEnergyPoints2023(kj: Double): Int = thresholdPoints(
        kj,
        doubleArrayOf(30.0, 90.0, 150.0, 210.0, 240.0, 270.0, 300.0, 330.0, 360.0, 390.0)
    )

    internal fun beverageSugarPoints2023(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(0.5, 2.0, 3.5, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0, 11.0)
    )

    internal fun beverageProteinPoints2023(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(1.2, 1.5, 1.8, 2.1, 2.4, 2.7, 3.0)
    )

    internal fun beverageFvlPoints2023(pct: Double): Int = when {
        pct > 80.0 -> 6
        pct > 60.0 -> 4
        pct > 40.0 -> 2
        else -> 0
    }

    // --- 2017 legacy point tables ---

    internal fun foodSugarPoints2017(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(4.5, 9.0, 13.5, 18.0, 22.5, 27.0, 31.0, 36.0, 40.0, 45.0)
    )

    internal fun sodiumPoints2017(mg: Double): Int = thresholdPoints(
        mg,
        doubleArrayOf(90.0, 180.0, 270.0, 360.0, 450.0, 540.0, 630.0, 720.0, 810.0, 900.0)
    )

    internal fun fibrePoints2017(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(0.9, 1.9, 2.8, 3.7, 4.7)
    )

    internal fun proteinPoints2017(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(1.6, 3.2, 4.8, 6.4, 8.0)
    )

    internal fun beverageEnergyPoints2017(kj: Double): Int = thresholdPoints(
        kj,
        doubleArrayOf(0.0, 30.0, 60.0, 90.0, 120.0, 150.0, 180.0, 210.0, 240.0, 270.0)
    )

    internal fun beverageSugarPoints2017(g: Double): Int = thresholdPoints(
        g,
        doubleArrayOf(0.0, 1.5, 3.0, 4.5, 6.0, 7.5, 9.0, 10.5, 12.0, 13.5)
    )

    internal fun beverageFvlPoints2017(pct: Double): Int = when {
        pct > 80.0 -> 10
        pct > 60.0 -> 4
        pct > 40.0 -> 2
        else -> 0
    }

    private fun thresholdPoints(value: Double, thresholds: DoubleArray): Int {
        var pts = 0
        for (t in thresholds) {
            if (value > t) pts++ else break
        }
        return pts
    }
}
