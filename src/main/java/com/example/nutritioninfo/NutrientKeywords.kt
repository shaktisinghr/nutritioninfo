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
    "Energy" to listOf("energy", "kcal", "calories", "valor energético", "valor energetico"),
    "Saturated Fat" to listOf(
        "(?<!trans[\\s\\-])saturated fat",
        "(?<!trans[\\s\\-])saturated[\\s\\-]fat",
        "\\bsaturates\\b",
        "grasas saturadas",
        "saturada"
    ),
    "Trans Fat" to listOf("trans fat", "trans[\\s\\-]fat", "\\btrans\\b", "grasas trans"),
    "Fat" to listOf("total fat", "fat(?!\\s*saturated|\\s*trans|\\s*mono|\\s*poly)", "grasas totales", "grasas", "gordura"),
    "Sugars" to listOf("total sugars", "of which sugars", "azúcares", "azucares", "(?<!added[\\s\\-])sugars?"),
    "Added Sugars" to listOf("added sugars", "added sugar", "azúcares añadidos"),
    "Carbohydrate" to listOf(
        "total carbohydrate",
        "carbohydrate(?!\\s*sugars)",
        "carbohydrates",
        "carbobydrate",
        "carbohydrate",
        "hidratos de carbono",
        "carbo"
    ),
    "Protein" to listOf("protein", "proteínas", "proteina"),
    "Fibre" to listOf("fibre", "fiber", "fibra"),
    "Salt" to listOf("salt", "sal"),
    "Sodium" to listOf("sodium", "sodio")
)

internal data class NutrientLabel(val name: String, val start: Int, val end: Int)

internal class NutrientLabels(keywords: Map<String, List<String>>) {
    private val patterns = keywords.flatMap { (name, aliases) ->
        aliases.filterNot { name == "Energy" && it == "kcal" }.map { alias ->
            name to Regex("\\b$alias\\b", RegexOption.IGNORE_CASE)
        }
    }

    fun findIn(source: String): List<NutrientLabel> {
        val candidates = patterns.flatMap { (name, pattern) ->
            pattern.findAll(source).map { NutrientLabel(name, it.range.first, it.range.last + 1) }
        }.sortedWith(compareBy<NutrientLabel> { it.start }.thenByDescending { it.end })
        val labels = mutableListOf<NutrientLabel>()
        for (candidate in candidates) {
            if (labels.lastOrNull()?.let { candidate.start < it.end } != true) labels.add(candidate)
        }
        return labels
    }

    companion object {
        val DEFAULT: NutrientLabels = NutrientLabels(nutrientKeywords)
    }
}
