package com.example.nutritioninfo.scoring

/**
 * Extracts an estimated Fruit, Vegetable & Legume (FVL) percentage from OCR text
 * (e.g. `"Tomato paste (60%)"` or `"100% Orange Juice"`).
 *
 * Explicitly excludes potatoes/starchy tubers and nuts/seeds per the 2023 Nutri-Score specification.
 */
object IngredientsFvlParser {

    private val ingredientsHeaderRegex = Regex("""\bingredients?\s*:?\s*""", RegexOption.IGNORE_CASE)

    // Eligible fruits, vegetables, and legumes (multi-word aliases ordered before shorter words).
    private val fvlTerms = listOf(
        "mixed fruit",
        "fruit pulp",
        "fruit puree",
        "fruit purée",
        "fruit juice",
        "orange juice",
        "apple juice",
        "grape juice",
        "mango pulp",
        "apple puree",
        "tomato paste",
        "tomato puree",
        "tomato purée",
        "green peas",
        "tomatoes",
        "tomato",
        "oranges",
        "orange",
        "mangoes",
        "mango",
        "apples",
        "apple",
        "bananas",
        "banana",
        "grapes",
        "grape",
        "strawberries",
        "strawberry",
        "blueberries",
        "blueberry",
        "raspberries",
        "raspberry",
        "berries",
        "berry",
        "pineapples",
        "pineapple",
        "lemons",
        "lemon",
        "limes",
        "lime",
        "guava",
        "papaya",
        "pomegranate",
        "peaches",
        "peach",
        "pears",
        "pear",
        "plums",
        "plum",
        "cherries",
        "cherry",
        "apricots",
        "apricot",
        "watermelon",
        "carrots",
        "carrot",
        "spinach",
        "onions",
        "onion",
        "garlic",
        "broccoli",
        "cauliflower",
        "cabbage",
        "capsicum",
        "peppers",
        "pepper",
        "peas",
        "pea",
        "beans",
        "bean",
        "lentils",
        "lentil",
        "chickpeas",
        "chickpea",
        "dal",
        "soya",
        "soy",
        "beetroot",
        "pumpkin",
        "mushrooms",
        "mushroom",
        "olives",
        "olive",
        "avocados",
        "avocado",
        "raisins",
        "raisin",
        "dates",
        "date",
        "figs",
        "fig"
    ).joinToString("|") { Regex.escape(it) }

    // Excluded items (starchy tubers, nuts, seeds) that must not count toward FVL %.
    private val excludedPrefixRegex = Regex(
        """\b(?:sweet\s+potato|potato(?:es)?|yam|cassava|tapioca|almond|cashew|peanut|walnut|pistachio|hazelnut|pecan|macadamia|sesame|chia|flax|sunflower|pumpkin\s+seed|nut)s?\b""",
        RegexOption.IGNORE_CASE
    )

    // Pattern 1: "<item> (60%)" or "<item> 60%"
    private val nameThenPercent = Regex(
        """\b($fvlTerms)\b(?:\s+[a-z]+){0,2}\s*\(?\s*(\d{1,3}(?:[.,]\d+)?)\s*%\s*\)?""",
        RegexOption.IGNORE_CASE
    )

    // Pattern 2: "100% <item>" or "60% <item>"
    private val percentThenName = Regex(
        """(\d{1,3}(?:[.,]\d+)?)\s*%\s*(?:[a-z]+\s+){0,1}\b($fvlTerms)\b""",
        RegexOption.IGNORE_CASE
    )

    fun extractFruitVegPercent(ocrText: String): Double? {
        if (ocrText.isBlank()) return null

        val headerMatch = ingredientsHeaderRegex.find(ocrText)
        val searchText = if (headerMatch != null) {
            ocrText.substring(headerMatch.range.last + 1)
        } else {
            ocrText
        }

        val usedRanges = mutableListOf<IntRange>()
        var total = 0.0
        var matchedAny = false

        fun overlaps(range: IntRange): Boolean =
            usedRanges.any { range.first <= it.last && it.first <= range.last }

        fun addMatch(range: IntRange, rawPercent: String) {
            if (overlaps(range)) return
            val snippet = searchText.substring(
                (range.first - 14).coerceAtLeast(0),
                (range.last + 14).coerceAtMost(searchText.length)
            )
            if (excludedPrefixRegex.containsMatchIn(snippet)) return
            val pct = rawPercent.replace(',', '.').toDoubleOrNull() ?: return
            if (!pct.isFinite() || pct <= 0.0 || pct > 100.0) return
            usedRanges += range
            total += pct
            matchedAny = true
        }

        for (m in nameThenPercent.findAll(searchText)) {
            addMatch(m.range, m.groupValues[2])
        }
        for (m in percentThenName.findAll(searchText)) {
            addMatch(m.range, m.groupValues[1])
        }

        return if (matchedAny) total.coerceIn(0.0, 100.0) else null
    }
}
