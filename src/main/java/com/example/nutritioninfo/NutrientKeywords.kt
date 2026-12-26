package com.example.nutritioninfo

import com.example.nutritioninfo.model.NutrientSource

data class NutrientData(
    val name: String,
    val value: Double,
    val unit: String,
    val source: NutrientSource = NutrientSource.OCR_TABLE,
    val confidence: Float = 1.0f
)

internal val nutrientKeywords = linkedMapOf(
    "Energy" to listOf("energy", "kcal", "calories", "valor energético", "valor energetico", "ऊर्जा"),
    "Saturated Fat" to listOf(
        "(?<!trans[\\s\\-])saturated fat",
        "(?<!trans[\\s\\-])saturated[\\s\\-]fat",
        "\\bsaturates\\b",
        "grasas saturadas",
        "saturada",
        "संतृप्त वसा"
    ),
    "Trans Fat" to listOf("trans fat", "trans[\\s\\-]fat", "\\btrans\\b", "grasas trans", "ट्रांस वसा"),
    "Fat" to listOf(
        "total fat",
        "fat(?!\\s*saturated|\\s*trans|\\s*mono|\\s*poly)",
        "grasas totales",
        "grasas",
        "gordura",
        "कुल वसा",
        "वसा"
    ),
    "Sugars" to listOf(
        "total sugars",
        "of which sugars",
        "azúcares",
        "azucares",
        "(?<!added[\\s\\-])sugars?",
        "कुल चीनी",
        "कुल शर्करा",
        "चीनी",
        "शर्करा"
    ),
    "Added Sugars" to listOf("added sugars", "added sugar", "azúcares añadidos", "अतिरिक्त शर्करा", "अतिरिक्त चीनी"),
    "Carbohydrate" to listOf(
        "total carbohydrate",
        "carbohydrate(?!\\s*sugars)",
        "carbohydrates",
        "carbobydrate",
        "carbohydrate",
        "hidratos de carbono",
        "carbo",
        "कार्बोहाइड्रेट"
    ),
    "Protein" to listOf("protein", "proteínas", "proteina", "प्रोटीन"),
    "Fibre" to listOf("fibre", "fiber", "fibra", "फाइबर", "रेशा"),
    "Salt" to listOf("salt", "sal", "नमक"),
    "Sodium" to listOf("sodium", "sodio", "सोडियम")
)

internal data class NutrientLabel(
    val name: String,
    val start: Int,
    val end: Int,
    val isAmbiguous: Boolean = false
)

internal class NutrientLabels(keywords: Map<String, List<String>>) {
    private val patterns = keywords.flatMap { (name, aliases) ->
        aliases.filterNot { name == "Energy" && it == "kcal" }.map { alias ->
            val hasNonAscii = alias.any { it.code > 127 }
            val regex = if (hasNonAscii) {
                Regex("(?:(?<![\\p{L}\\p{M}])$alias(?![\\p{L}\\p{M}]))", RegexOption.IGNORE_CASE)
            } else {
                Regex("\\b$alias\\b", RegexOption.IGNORE_CASE)
            }
            Triple(name, regex, alias in ambiguousAliases)
        }
    }

    fun findIn(source: String): List<NutrientLabel> {
        val candidates = patterns.flatMap { (name, pattern, ambiguous) ->
            pattern.findAll(source).map {
                NutrientLabel(name, it.range.first, it.range.last + 1, isAmbiguous = ambiguous)
            }
        }.sortedWith(compareBy<NutrientLabel> { it.start }.thenByDescending { it.end })
        val labels = mutableListOf<NutrientLabel>()
        for (candidate in candidates) {
            if (labels.lastOrNull()?.let { candidate.start < it.end } != true) labels.add(candidate)
        }
        return labels
    }

    companion object {
        private val ambiguousAliases = setOf("\\btrans\\b", "carbo", "sal")
        val DEFAULT: NutrientLabels = NutrientLabels(nutrientKeywords)
    }
}
