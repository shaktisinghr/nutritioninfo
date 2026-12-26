package com.example.nutritioninfo

import android.util.Log
import com.example.nutritioninfo.model.NutrientSource
import com.example.nutritioninfo.scoring.PlausibilityScorer
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import kotlin.math.abs

enum class GenAiAvailability {
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE
}

sealed interface GenAiDownloadState {
    data object Started : GenAiDownloadState
    data class InProgress(val bytesDownloaded: Long) : GenAiDownloadState
    data object Completed : GenAiDownloadState
    data class Failed(val message: String?) : GenAiDownloadState
}

/**
 * Optional on-device Gemini Nano reconciler via ML Kit GenAI Prompt API.
 *
 * Key safeguards:
 * - Only runs when AICore reports [FeatureStatus.AVAILABLE] (with explicit download/warmup helpers).
 * - Triggered when deterministic parsing has low plausibility or is missing mandatory Nutri-Score inputs.
 * - Grounding check: accepts an AI value only if its number occurs in the chosen scan's OCR text
 *   (or matches a kJ->kcal or g<->mg conversion of a token in the OCR text).
 * - Plausibility gate: rejects AI additions that introduce hierarchy/range/mass-balance violations.
 * - Provenance: marks AI-supplied values with [NutrientSource.AI_SUGGESTED].
 */
internal class GenAiNutritionParser {
    private val modelLazy: Lazy<GenerativeModel> = lazy { Generation.getClient() }
    private val model: GenerativeModel get() = modelLazy.value

    suspend fun checkAvailability(): GenAiAvailability = try {
        when (model.checkStatus()) {
            FeatureStatus.AVAILABLE -> GenAiAvailability.AVAILABLE
            FeatureStatus.DOWNLOADABLE -> GenAiAvailability.DOWNLOADABLE
            FeatureStatus.DOWNLOADING -> GenAiAvailability.DOWNLOADING
            else -> GenAiAvailability.UNAVAILABLE
        }
    } catch (e: Exception) {
        if (BuildConfig.DEBUG) Log.d(TAG, "GenAI status check unavailable", e)
        GenAiAvailability.UNAVAILABLE
    }

    suspend fun warmup() {
        runCatching {
            if (model.checkStatus() == FeatureStatus.AVAILABLE) {
                model.warmup()
            }
        }
    }

    fun downloadModel(): Flow<GenAiDownloadState> = model.download()
        .map { status ->
            when (status) {
                is DownloadStatus.DownloadStarted -> GenAiDownloadState.Started
                is DownloadStatus.DownloadProgress -> GenAiDownloadState.InProgress(status.totalBytesDownloaded)
                is DownloadStatus.DownloadCompleted -> GenAiDownloadState.Completed
                is DownloadStatus.DownloadFailed -> GenAiDownloadState.Failed(status.e.message)
            }
        }
        .catch { e -> emit(GenAiDownloadState.Failed(e.message)) }

    suspend fun supplement(chosenOcrText: String, base: ParsedLabel): ParsedLabel {
        if (chosenOcrText.isBlank() || !shouldInvoke(base)) return base
        val extracted = extractNutrients(chosenOcrText, base) ?: return base
        if (extracted.isEmpty()) return base
        return mergeGrounded(chosenOcrText, base, extracted)
    }

    suspend fun extractNutrients(
        chosenOcrText: String,
        existing: ParsedLabel? = null
    ): Map<String, NutrientData>? {
        return try {
            val status = model.checkStatus()
            if (status != FeatureStatus.AVAILABLE) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "ML Kit GenAI not available on this device (status=$status); skipping.")
                }
                return null
            }

            val prompt = buildPrompt(chosenOcrText, existing)
            val response = model.generateContent(
                generateContentRequest(TextPart(prompt)) {
                    temperature = 0.0f
                    maxOutputTokens = 256
                }
            )
            val raw = response.candidates.firstOrNull()?.text ?: return null
            if (BuildConfig.DEBUG) Log.d(TAG, "ML Kit GenAI raw response: $raw")
            parseJsonResponse(raw)
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit GenAI inference failed; falling back to heuristic parser", e)
            null
        }
    }

    fun close() {
        if (modelLazy.isInitialized()) {
            runCatching { model.close() }
        }
    }

    companion object {
        private const val TAG = "GenAiNutritionParser"
        private const val AI_CONFIDENCE = 0.7f
        private val numberExtractRegex = Regex("""\d+(?:[.,]\d+)?""")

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

        /**
         * Trigger AI reconciliation when deterministic parsing is missing mandatory Nutri-Score
         * inputs or has plausibility violations, rather than an arbitrary nutrient count.
         */
        internal fun shouldInvoke(parsed: ParsedLabel): Boolean {
            return PlausibilityScorer.evaluate(parsed).isLowPlausibility
        }

        internal fun buildPrompt(ocrText: String, existing: ParsedLabel? = null): String {
            val candidateSummary = existing?.nutrients?.takeIf { it.isNotEmpty() }?.entries
                ?.joinToString(", ") { (k, v) -> "\"$k\": ${v.value}" }
            val existingSection = if (candidateSummary != null) {
                "\nAlready parsed candidates (verify or fill missing): {$candidateSummary}\n"
            } else {
                ""
            }
            return """
                Extract per-100g (or per-100ml) nutrition values from the OCR text below.
                Only output numbers that actually appear in the OCR text (or exact kJ-to-kcal / g-to-mg conversions).
                Return ONLY a JSON object using these exact keys (omit missing nutrients):
                "Energy" (kcal), "Fat" (g), "Saturated Fat" (g), "Trans Fat" (g), "Carbohydrate" (g),
                "Sugars" (g), "Added Sugars" (g), "Protein" (g), "Fibre" (g), "Salt" (g), "Sodium" (mg).
                Use numeric values only. Ignore % RDA and per-serving columns.
                $existingSection
                OCR text:
                $ocrText
            """.trimIndent()
        }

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
                    is String -> numberExtractRegex.find(rawVal)?.value?.replace(',', '.')?.toDoubleOrNull()
                    else -> null
                } ?: continue
                if (!value.isFinite() || value < 0) continue
                if (name != "Energy" && name != "Sodium" && value > 100.0) continue
                if (name == "Energy" && value > 950.0) continue
                if (name == "Sodium" && value > 40000.0) continue
                result[name] = NutrientData(
                    name = name,
                    value = value,
                    unit = unit,
                    source = NutrientSource.AI_SUGGESTED,
                    confidence = AI_CONFIDENCE
                )
            }
            return result
        }

        internal fun extractNumberTokens(ocrText: String): List<Double> {
            return numberExtractRegex.findAll(ocrText)
                .mapNotNull { it.value.replace(',', '.').toDoubleOrNull() }
                .filter { it.isFinite() }
                .toList()
        }

        /**
         * Grounding check: accept an AI-proposed value only if the number occurs in the OCR text,
         * or matches a direct unit conversion (kJ->kcal for Energy, g->mg or salt->sodium for Sodium).
         */
        internal fun isGroundedInOcr(name: String, value: Double, tokens: List<Double>): Boolean {
            if (tokens.any { abs(it - value) <= 0.051 }) return true
            return when (name) {
                "Energy" -> tokens.any { abs(it / 4.184 - value) <= 1.2 }
                "Sodium" -> tokens.any {
                    abs(it * 1000.0 - value) <= 5.0 || abs(it * 400.0 - value) <= 5.0
                }
                "Salt" -> tokens.any { abs(it * 2.5 / 1000.0 - value) <= 0.051 }
                else -> tokens.any { abs(it / 1000.0 - value) <= 0.051 }
            }
        }

        /**
         * Merges grounded AI candidates into [base], accepting each addition only if it does not
         * increase plausibility violations.
         */
        internal fun mergeGrounded(
            chosenOcrText: String,
            base: ParsedLabel,
            aiCandidates: Map<String, NutrientData>
        ): ParsedLabel {
            val tokens = extractNumberTokens(chosenOcrText)
            if (tokens.isEmpty()) return base

            val merged = base.nutrients.toMutableMap()
            var currentLabel = base
            var currentReport = PlausibilityScorer.evaluate(currentLabel)

            for ((name, candidate) in aiCandidates) {
                if (name in merged) continue
                if (!isGroundedInOcr(name, candidate.value, tokens)) continue

                val trialMap = merged.toMutableMap().apply {
                    put(name, candidate.copy(source = NutrientSource.AI_SUGGESTED, confidence = AI_CONFIDENCE))
                }
                val trialLabel = currentLabel.copy(nutrients = trialMap)
                val trialReport = PlausibilityScorer.evaluate(trialLabel)
                if (trialReport.totalViolations <= currentReport.totalViolations &&
                    trialReport.score >= currentReport.score
                ) {
                    merged[name] = candidate.copy(source = NutrientSource.AI_SUGGESTED, confidence = AI_CONFIDENCE)
                    currentLabel = trialLabel
                    currentReport = trialReport
                }
            }
            return currentLabel
        }
    }
}
