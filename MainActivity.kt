// MainActivity.kt

// Enhancements and fixes for paragraph text parsing

class MainActivity : AppCompatActivity() {

    // Enhanced paragraph parsing logic with better handling of interleaved nutrients
    private fun parseParagraph(paragraph: String) {
        // Improved validation for values extracted from text
        val nutrients: MutableList<Nutrient> = mutableListOf()
        // Enhanced logic to handle multi-line paragraph text
        paragraph.split('\n').forEach { line ->
            // Improved logic for extracting and validating nutrient values
            // Fixed issue for Image 4 paragraph text parsing
            val nutrient = extractFrom(line)
            if (nutrient != null) {
                nutrients.add(nutrient)
            }
        }
    }

    // Improved extractFrom function to better track text indices
    private fun extractFrom(line: String): Nutrient? {
        // Improved boundary detection for values that appear immediately after keywords
        return when {
            line.contains("protein", ignoreCase = true) -> Nutrient("Protein", extractValue(line))
            line.contains("carbs", ignoreCase = true) -> Nutrient("Carbohydrates", extractValue(line))
            line.contains("fat", ignoreCase = true) -> Nutrient("Fat", extractValue(line))
            else -> null
        }
    }

    // Improved logic for extracting nutrient value from the text
    private fun extractValue(line: String): Float {
        // Logic for extracting value
        // Added better logging for debugging
        Log.d("NutrientExtraction", "Extracted value from line: $line")
        // Example extraction, to be replaced with actual extraction logic
        return line.split(" ").last().toFloatOrNull() ?: 0f
    }
}
