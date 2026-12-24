package com.example.nutritioninfo

data class NutrientData(val name: String, val value: Double, val unit: String)

internal val nutrientKeywords = linkedMapOf(
    "Energy" to listOf("energy", "kcal", "calories", "valor energético", "valor energetico"),
    "Saturated Fat" to listOf("(?<!trans[\\s\\-])saturated fat", "(?<!trans[\\s\\-])saturated[\\s\\-]fat", "\\bsaturates\\b", "grasas saturadas", "saturada"),
    "Trans Fat" to listOf("trans fat", "trans[\\s\\-]fat", "\\btrans\\b", "grasas trans"),
    "Fat" to listOf("total fat", "fat(?!\\s*saturated|\\s*trans|\\s*mono|\\s*poly)", "grasas totales", "grasas", "gordura"),
    "Sugars" to listOf("total sugars", "of which sugars", "azúcares", "azucares", "(?<!added[\\s\\-])sugars?"),
    "Added Sugars" to listOf("added sugars", "added sugar", "azúcares añadidos"),
    "Carbohydrate" to listOf("total carbohydrate", "carbohydrate(?!\\s*sugars)", "carbohydrates", "carbobydrate", "carbohydrate", "hidratos de carbono", "carbo"),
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
}

internal object ParagraphNutritionParser {
    fun parse(text: String, keywords: Map<String, List<String>>): Map<String, NutrientData>? {
        if (!Regex("""\bper\s*100\s*(?:g|ml)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)) return null

        val matcher = NutrientLabels(keywords)
        val withoutParentheses = text.replace(Regex("""\([^)]*\)"""), " ")
        if (withoutParentheses.lines().none { matcher.findIn(it).size >= 2 }) return null

        val labels = matcher.findIn(withoutParentheses)
        val valueRegex = Regex("""^\s*[:=\-]?\s*(\d+(?:[.,]\d+)?)\s*(kcal|kj|mg|g)\b""", RegexOption.IGNORE_CASE)
        val nutrients = mutableMapOf<String, NutrientData>()
        labels.forEachIndexed { index, label ->
            val end = labels.getOrNull(index + 1)?.start ?: withoutParentheses.length
            val match = valueRegex.find(withoutParentheses.substring(label.end, end)) ?: return@forEachIndexed
            val value = match.groupValues[1].replace(",", ".").toDoubleOrNull() ?: return@forEachIndexed
            val unit = match.groupValues[2].lowercase()
            val converted = when {
                label.name == "Energy" && unit == "kj" -> value / 4.184
                label.name == "Energy" && unit == "kcal" -> value
                label.name == "Sodium" && unit == "g" -> value * 1000
                label.name == "Sodium" && unit == "mg" -> value
                label.name != "Energy" && label.name != "Sodium" && unit == "g" -> value
                label.name != "Energy" && label.name != "Sodium" && unit == "mg" -> value / 1000
                else -> return@forEachIndexed
            }
            nutrients.putIfAbsent(label.name, NutrientData(label.name, converted,
                if (label.name == "Energy") "kcal" else if (label.name == "Sodium") "mg" else "g"))
        }
        return nutrients
    }
}
