package com.example.nutritioninfo.scoring

import com.example.nutritioninfo.model.Nutrient

enum class TrafficLightLevel {
    LOW,
    MEDIUM,
    HIGH
}

/**
 * Evaluates UK FSA-style per-100g / per-100ml traffic-light levels for key nutrients.
 */
object TrafficLightEvaluator {
    fun evaluate(nutrient: Nutrient, per100Value: Double, isLiquid: Boolean): TrafficLightLevel? {
        return when (nutrient) {
            Nutrient.FAT -> if (isLiquid) {
                level(per100Value, lowMax = 1.5, highMin = 8.75)
            } else {
                level(per100Value, lowMax = 3.0, highMin = 17.5)
            }
            Nutrient.SATURATED_FAT -> if (isLiquid) {
                level(per100Value, lowMax = 0.75, highMin = 2.5)
            } else {
                level(per100Value, lowMax = 1.5, highMin = 5.0)
            }
            Nutrient.SUGARS -> if (isLiquid) {
                level(per100Value, lowMax = 2.5, highMin = 11.25)
            } else {
                level(per100Value, lowMax = 5.0, highMin = 22.5)
            }
            Nutrient.SALT -> if (isLiquid) {
                level(per100Value, lowMax = 0.3, highMin = 0.75)
            } else {
                level(per100Value, lowMax = 0.3, highMin = 1.5)
            }
            Nutrient.SODIUM -> if (isLiquid) {
                level(per100Value, lowMax = 120.0, highMin = 300.0)
            } else {
                level(per100Value, lowMax = 120.0, highMin = 600.0)
            }
            else -> null
        }
    }

    private fun level(value: Double, lowMax: Double, highMin: Double): TrafficLightLevel = when {
        value <= lowMax -> TrafficLightLevel.LOW
        value <= highMin -> TrafficLightLevel.MEDIUM
        else -> TrafficLightLevel.HIGH
    }
}
