package com.example.nutritioninfo

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executor

internal data class LabelRecognition(val label: ParsedLabel, val text: String)

internal object NutritionLabelOcr {
    // Limit the size of the intermediate bitmaps and leave readable, full-size photos alone.
    private const val MAX_RETRY_EDGE = 800
    private const val MAX_UNIFORM_RETRY_EDGE = 1200
    private val labelMatcher = NutrientLabels(nutrientKeywords)
    private val ocrGlitchPattern = Regex("""\b09\b|\.{3,}|(?<=\s)s\.?\d|(?<=\d)9\b""")
    private val dotLeaderPattern = Regex("""\.{3,}""")

    fun recognize(bitmap: Bitmap, rotation: Int, executor: Executor): Task<LabelRecognition> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        fun scan(horizontalScale: Float, verticalScale: Float): Task<Text> {
            val sideways = rotation == 90 || rotation == 270
            val width = if (sideways) (bitmap.width * verticalScale).toInt() else (bitmap.width * horizontalScale).toInt()
            val height = if (sideways) (bitmap.height * horizontalScale).toInt() else (bitmap.height * verticalScale).toInt()
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            return recognizer.process(InputImage.fromBitmap(scaled, rotation))
        }

        return recognizer.process(InputImage.fromBitmap(bitmap, rotation)).onSuccessTask(executor) { original ->
            val originalParsed = NutritionLabelParser.parse(original)
            val maxEdge = maxOf(bitmap.width, bitmap.height)
            val heights = narrowCellHeights(original)
            if (heights.size >= 3 && maxEdge <= MAX_RETRY_EDGE) {
                scan(3f, 2f).onSuccessTask(executor) { wide ->
                    val parsed = NutritionLabelParser.parse(wide)
                    if (heights.count { it < 12 } < 3) {
                        Tasks.forResult(LabelRecognition(parsed, wide.text))
                    } else {
                        // Taller glyphs help with tightly spaced rows, but can hide individual cells.
                        scan(3f, 2.5f).onSuccessTask(executor) { tall ->
                            val dense = NutritionLabelParser.parse(tall)
                            val combined = dense.copy(nutrients = parsed.nutrients + dense.nutrients)
                            Tasks.forResult(LabelRecognition(combined, "${wide.text}\n--- Taller scan ---\n${tall.text}"))
                        }
                    }
                }
            } else if (maxEdge <= MAX_UNIFORM_RETRY_EDGE &&
                (condensedCellCount(original) >= 3 || shouldRetryUniformUpscale(original, originalParsed))
            ) {
                val widen = condensedCellCount(original) >= 3 || dotLeaderPattern.containsMatchIn(original.text)
                val (hScale, vScale) = if (widen) 2.4f to 1.5f else 2f to 2f
                scan(hScale, vScale).onSuccessTask(executor) { upscaled ->
                    val upscaledParsed = NutritionLabelParser.parse(upscaled)
                    val chosen = selectBetterParse(original, originalParsed, upscaled, upscaledParsed)
                    Tasks.forResult(LabelRecognition(chosen, "${original.text}\n--- Retry scan (${hScale}x${vScale}) ---\n${upscaled.text}"))
                }
            } else {
                Tasks.forResult(LabelRecognition(originalParsed, original.text))
            }
        }.addOnCompleteListener { recognizer.close() }
    }

    private fun shouldRetryUniformUpscale(original: Text, parsed: ParsedLabel): Boolean {
        val text = original.text
        if (text.isBlank()) return false
        val detectedLabels = labelMatcher.findIn(text.lowercase()).map { it.name }.toSet()
        // Retry if recognized nutrient labels are missing values, or if OCR produced typical
        // small-font artifacts (e.g. "09" for "0g", dot leaders, or "S74" for "57.4").
        if (detectedLabels.size > parsed.nutrients.size) return true
        return ocrGlitchPattern.containsMatchIn(text.lowercase())
    }

    private fun consistencyViolations(parsed: ParsedLabel): Int {
        var violations = 0
        val carb = parsed.nutrients["Carbohydrate"]?.value
        val sugars = parsed.nutrients["Sugars"]?.value
        val added = parsed.nutrients["Added Sugars"]?.value
        val fat = parsed.nutrients["Fat"]?.value
        val sat = parsed.nutrients["Saturated Fat"]?.value
        val fibre = parsed.nutrients["Fibre"]?.value
        if (carb != null && sugars != null && sugars > carb + 0.1) violations++
        if (sugars != null && added != null && added > sugars + 0.1) violations++
        if (fat != null && sat != null && sat > fat + 0.1) violations++
        if (carb != null && fibre != null && fibre > carb + 0.1) violations++
        return violations
    }

    private fun selectBetterParse(
        original: Text,
        originalParsed: ParsedLabel,
        upscaled: Text,
        upscaledParsed: ParsedLabel
    ): ParsedLabel {
        val origCount = originalParsed.nutrients.size
        val upCount = upscaledParsed.nutrients.size
        val base = when {
            upCount > origCount -> upscaledParsed.copy(
                nutrients = originalParsed.nutrients + upscaledParsed.nutrients
            )
            origCount > upCount -> originalParsed.copy(
                nutrients = upscaledParsed.nutrients + originalParsed.nutrients
            )
            else -> {
                val origViolations = consistencyViolations(originalParsed)
                val upViolations = consistencyViolations(upscaledParsed)
                if (upViolations != origViolations) {
                    if (upViolations < origViolations) upscaledParsed else originalParsed
                } else {
                    val origGlitches = ocrGlitchPattern.findAll(original.text.lowercase()).count()
                    val upGlitches = ocrGlitchPattern.findAll(upscaled.text.lowercase()).count()
                    if (upGlitches <= origGlitches) upscaledParsed else originalParsed
                }
            }
        }
        // If the chosen parse still has a Carb < Sugars violation (e.g. dot leader clipped the
        // leading digit of Carbohydrate), prefer the other scan's Carbohydrate if it is consistent.
        val merged = base.nutrients.toMutableMap()
        val other = if (base === upscaledParsed) originalParsed.nutrients else upscaledParsed.nutrients
        val sugars = merged["Sugars"]?.value
        val carb = merged["Carbohydrate"]?.value
        val otherCarb = other["Carbohydrate"]
        if (sugars != null && carb != null && sugars > carb + 0.1 && otherCarb != null && otherCarb.value >= sugars - 0.1) {
            merged["Carbohydrate"] = otherCarb
        }
        return base.copy(nutrients = merged)
    }

    // Scale-independent detector for narrow/condensed nutrient label fonts (e.g. Kellogg's tables).
    private fun condensedCellCount(text: Text) = text.textBlocks.flatMap { it.lines }.count { line ->
        val box = line.boundingBox ?: return@count false
        line.text.length >= 6 &&
            line.text.all { c -> c.isLetter() || c == ' ' } &&
            labelMatcher.findIn(line.text.lowercase()).isNotEmpty() &&
            box.height() in 10..26 &&
            box.width().toFloat() / line.text.length < box.height() * 0.46f
    }

    // Look for narrow standalone names, not inline amounts or percentage footnotes.
    private fun narrowCellHeights(text: Text) = text.textBlocks.flatMap { it.lines }.mapNotNull { line ->
        val box = line.boundingBox ?: return@mapNotNull null
        box.height().takeIf {
            line.text.length >= 4 && line.text.all { c -> c.isLetter() || c == ' ' } &&
                it <= 18 && box.width() <= 6 * line.text.length
        }
    }
}
