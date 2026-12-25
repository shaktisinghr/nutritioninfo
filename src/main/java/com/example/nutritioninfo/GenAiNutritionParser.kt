package com.example.nutritioninfo

import android.util.Log
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Optional on-device Gemini Nano fallback via ML Kit GenAI Prompt API.
 * Only executes when AICore reports [FeatureStatus.AVAILABLE]; otherwise returns null
 * so the deterministic OCR parser remains fast and offline-safe on all devices.
 */
internal class GenAiNutritionParser {
    private val model by lazy { Generation.getClient() }
    @Volatile private var initialized = false

    suspend fun supplement(ocrText: String, base: ParsedLabel): ParsedLabel = withContext(Dispatchers.IO) {
        if (ocrText.isBlank()) return@withContext base
        val extracted = extractNutrients(ocrText) ?: return@withContext base
        if (extracted.isEmpty()) return@withContext base

        val merged = base.nutrients.toMutableMap()
        extracted.forEach { (name, data) -> merged.putIfAbsent(name, data) }
        base.copy(nutrients = merged)
    }

    suspend fun extractNutrients(ocrText: String): Map<String, NutrientData>? = withContext(Dispatchers.IO) {
        try {
            initialized = true
            val status = model.checkStatus()
            if (status != FeatureStatus.AVAILABLE) {
                Log.d(TAG, "ML Kit GenAI not available on this device (status=$status); skipping.")
                return@withContext null
            }

            val prompt = buildPrompt(ocrText)
            val response = model.generateContent(
                generateContentRequest(TextPart(prompt)) {
                    temperature = 0.0f
                    maxOutputTokens = 256
                }
            )
            val raw = response.candidates.firstOrNull()?.text ?: return@withContext null
            Log.d(TAG, "ML Kit GenAI raw response: $raw")
            parseJsonResponse(raw)
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit GenAI inference failed; falling back to heuristic parser", e)
            null
        }
    }

    fun close() {
        if (initialized) {
            runCatching { model.close() }
        }
    }

    companion object {
        private const val TAG = "GenAiNutritionParser"

        internal val expectedUnits = mapOf(
            "Energy" to "kcal",
            "Fat" to "g",
            "Saturated Fat" to "g",
            "Trans Fat" to "g",
            "Carbohydrate" to "g",
            "Sugars" to "g",
            "Added Sugars" to "g",
            "Protein" to "g",
            "Fibre" to "g",
            "Salt" to "g",
            "Sodium" to "mg"
        )

        internal fun buildPrompt(ocrText: String): String = """
            Extract per-100g (or per-100ml) nutrition values from the OCR text below.
            Return ONLY a JSON object using these exact keys (omit missing nutrients):
            "Energy" (kcal), "Fat" (g), "Saturated Fat" (g), "Trans Fat" (g), "Carbohydrate" (g),
            "Sugars" (g), "Added Sugars" (g), "Protein" (g), "Fibre" (g), "Salt" (g), "Sodium" (mg).
            Use numeric values only. Ignore % RDA and per-serving columns.

            OCR text:
            $ocrText
        """.trimIndent()

        internal fun parseJsonResponse(raw: String): Map<String, NutrientData> {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) return emptyMap()

            val json = runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
                ?: return emptyMap()
            val result = linkedMapOf<String, NutrientData>()
            for ((name, unit) in expectedUnits) {
                if (!json.has(name) || json.isNull(name)) continue
                val value = when (val rawVal = json.opt(name)) {
                    is Number -> rawVal.toDouble()
                    is String -> Regex("""\d+(?:[.,]\d+)?""").find(rawVal)?.value?.replace(',', '.')?.toDoubleOrNull()
                    else -> null
                } ?: continue
                if (!value.isFinite() || value < 0) continue
                if (name != "Energy" && name != "Sodium" && value > 100.0) continue
                result[name] = NutrientData(name, value, unit)
            }
            return result
        }
    }
}
