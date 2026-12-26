package com.example.nutritioninfo

import com.example.nutritioninfo.model.NutrientSource

internal object ParagraphNutritionParser {
    private val per100Regex = Regex("""\bper\s*100\s*(?:g|ml)\b""", RegexOption.IGNORE_CASE)
    private val nonUnitParen = Regex("""\((?!\s*(?:kcal|kj|mg|g|9)\s*\))[^)]*\)""", RegexOption.IGNORE_CASE)
    private val leadingUnitParen = Regex("""^\s*\(\s*(kcal|kj|mg|g|9)\s*\)""", RegexOption.IGNORE_CASE)
    private val dotDecimalRegex = Regex("""\d+\.\d+""")
    private val trailingUnitValueDot = Regex("""^\s*[:=\-]?\s*(\d+(?:\.\d+)?)\s*(kcal|kj|mg|g)\b""", RegexOption.IGNORE_CASE)
    private val trailingUnitValueAny = Regex("""^\s*[:=\-]?\s*(\d+(?:[.,]\d+)?)\s*(kcal|kj|mg|g)\b""", RegexOption.IGNORE_CASE)
    private val bareValueDot = Regex("""^\s*[:=\-]?\s*(\d+(?:\.\d+)?)(?!\d)(?!\s*%)""")
    private val bareValueAny = Regex("""^\s*[:=\-]?\s*(\d+(?:[.,]\d+)?)(?!\d)(?!\s*%)""")
    private val ingredientsLine = Regex("""^\s*ingredients\b|\bingredients\s*:""", RegexOption.IGNORE_CASE)

    fun parse(text: String, keywords: Map<String, List<String>> = nutrientKeywords): Map<String, NutrientData>? {
        if (!per100Regex.containsMatchIn(text)) return null

        val matcher = if (keywords === nutrientKeywords) NutrientLabels.DEFAULT else NutrientLabels(keywords)
        val filteredText = text.lines()
            .filterNot { ingredientsLine.containsMatchIn(it) }
            .joinToString("\n")
        val cleaned = filteredText.replace(nonUnitParen, " ")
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
                    name = label.name,
                    value = converted,
                    unit = if (label.name == "Energy") "kcal" else if (label.name == "Sodium") "mg" else "g",
                    source = NutrientSource.OCR_PARAGRAPH
                )
            )
        }
        // Only claim the text as a paragraph label if we actually parsed multiple nutrients;
        // otherwise fall through to the table parser (e.g. tables with RDA footnotes or ingredient lists).
        return nutrients.takeIf { it.size >= 2 }
    }
}
