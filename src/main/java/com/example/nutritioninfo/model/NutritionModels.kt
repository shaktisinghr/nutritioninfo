package com.example.nutritioninfo.model

enum class NutrientUnit(val symbol: String) {
    KCAL("kcal"),
    GRAM("g"),
    MILLIGRAM("mg")
}

enum class Nutrient(val displayName: String, val unit: NutrientUnit) {
    ENERGY("Energy", NutrientUnit.KCAL),
    FAT("Fat", NutrientUnit.GRAM),
    SATURATED_FAT("Saturated Fat", NutrientUnit.GRAM),
    TRANS_FAT("Trans Fat", NutrientUnit.GRAM),
    CARBOHYDRATE("Carbohydrate", NutrientUnit.GRAM),
    SUGARS("Sugars", NutrientUnit.GRAM),
    ADDED_SUGARS("Added Sugars", NutrientUnit.GRAM),
    PROTEIN("Protein", NutrientUnit.GRAM),
    FIBRE("Fibre", NutrientUnit.GRAM),
    SALT("Salt", NutrientUnit.GRAM),
    SODIUM("Sodium", NutrientUnit.MILLIGRAM);

    companion object {
        private val byDisplayName = entries.associateBy { it.displayName }
        val displayOrder: List<Nutrient> = entries

        fun fromDisplayName(name: String): Nutrient? = byDisplayName[name]
    }
}

enum class NutrientSource {
    OCR_TABLE,
    OCR_PARAGRAPH,
    AI_SUGGESTED,
    USER_EDITED
}

enum class LabelBasis {
    PER_100G,
    PER_100ML,
    PER_SERVING_SCALED
}

data class NutrientValue(
    val nutrient: Nutrient,
    val per100: Double,
    val source: NutrientSource = NutrientSource.OCR_TABLE,
    val confidence: Float = 1.0f
)
