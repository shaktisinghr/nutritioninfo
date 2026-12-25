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
    private val per100Regex = Regex("""\bper\s*100\s*(?:g|ml)\b""", RegexOption.IGNORE_CASE)
    private val nonUnitParen = Regex("""\((?!\s*(?:kcal|kj|mg|g|9)\s*\))[^)]*\)""", RegexOption.IGNORE_CASE)
    private val leadingUnitParen = Regex("""^\s*\(\s*(kcal|kj|mg|g|9)\s*\)""", RegexOption.IGNORE_CASE)
    private val dotDecimalRegex = Regex("""\d+\.\d+""")
    private val trailingUnitValueDot = Regex("""^\s*[:=\-]?\s*(\d+(?:\.\d+)?)\s*(kcal|kj|mg|g)\b""", RegexOption.IGNORE_CASE)
    private val trailingUnitValueAny = Regex("""^\s*[:=\-]?\s*(\d+(?:[.,]\d+)?)\s*(kcal|kj|mg|g)\b""", RegexOption.IGNORE_CASE)
    private val bareValueDot = Regex("""^\s*[:=\-]?\s*(\d+(?:\.\d+)?)(?!\d)(?!\s*%)""")
    private val bareValueAny = Regex("""^\s*[:=\-]?\s*(\d+(?:[.,]\d+)?)(?!\d)(?!\s*%)""")

    fun parse(text: String, keywords: Map<String, List<String>>): Map<String, NutrientData>? {
        if (!per100Regex.containsMatchIn(text)) return null

        val matcher = NutrientLabels(keywords)
        val cleaned = text.replace(nonUnitParen, " ")
        if (cleaned.lines().none { matcher.findIn(it).size >= 2 }) return null

        val usesDotDecimals = dotDecimalRegex.containsMatchIn(cleaned)
        val trailingValueRegex = if (usesDotDecimals) trailingUnitValueDot else trailingUnitValueAny
        val bareValueRegex = if (usesDotDecimals) bareValueDot else bareValueAny

        val labels = matcher.findIn(cleaned)
        val nutrients = mutableMapOf<String, NutrientData>()
        labels.forEachIndexed { index, label ->
            val end = labels.getOrNull(index + 1)?.start ?: cleaned.length
            val segment = cleaned.substring(label.end, end)

            val parenUnit = leadingUnitParen.find(segment)
            val (rawValue, rawUnit) = if (parenUnit != null) {
                val afterUnit = segment.substring(parenUnit.range.last + 1)
                val valueMatch = bareValueRegex.find(afterUnit) ?: return@forEachIndexed
                val u = parenUnit.groupValues[1].lowercase().let { if (it == "9") "g" else it }
                valueMatch.groupValues[1] to u
            } else {
                val match = trailingValueRegex.find(segment) ?: return@forEachIndexed
                match.groupValues[1] to match.groupValues[2].lowercase()
            }

            val value = rawValue.replace(",", ".").toDoubleOrNull() ?: return@forEachIndexed
            val converted = when {
                label.name == "Energy" && rawUnit == "kj" -> value / 4.184
                label.name == "Energy" && rawUnit == "kcal" -> value
                label.name == "Sodium" && rawUnit == "g" -> value * 1000
                label.name == "Sodium" && rawUnit == "mg" -> value
                label.name != "Energy" && label.name != "Sodium" && rawUnit == "g" -> value
                label.name != "Energy" && label.name != "Sodium" && rawUnit == "mg" -> value / 1000
                else -> return@forEachIndexed
            }
            nutrients.putIfAbsent(
                label.name,
                NutrientData(
                    label.name,
                    converted,
                    if (label.name == "Energy") "kcal" else if (label.name == "Sodium") "mg" else "g"
                )
            )
        }
        // Only claim the text as a paragraph label if we actually parsed multiple nutrients;
        // otherwise fall through to the table parser (e.g. tables with RDA footnotes or ingredient lists).
        return nutrients.takeIf { it.size >= 2 }
    }
}
