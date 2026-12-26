package com.example.nutritioninfo

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.core.graphics.scale
import com.example.nutritioninfo.scoring.PlausibilityScorer
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Result of running OCR + deterministic parsing.
 * [text] contains ONLY the chosen scan's OCR text (used by GenAI reconciliation);
 * [debugTranscript] may include intermediate retry scans for test failure diagnostics.
 */
internal data class LabelRecognition(
    val label: ParsedLabel,
    val text: String,
    val debugTranscript: String = text
)

internal enum class OcrPassStage {
    READING,
    ENHANCING
}

internal object NutritionLabelOcr {
    // Limit the size of intermediate bitmaps and use ROI crop on larger camera frames.
    private const val MAX_RETRY_EDGE = 800
    private const val MAX_UNIFORM_RETRY_EDGE = 1200
    private const val TARGET_ROI_LINE_PX = 28f
    private const val MAX_ROI_OUTPUT_EDGE = 2400

    private val labelMatcher = NutrientLabels.DEFAULT

    // Matches typical small-font OCR glitches ("09" for "0g", dot leaders, "s.7" for "5.7",
    // unlabelled trailing "9" at end of cell or ".XX9" / "X09") without flagging "19 g" or "39 kcal".
    internal val ocrGlitchPattern = Regex(
        """\b09\b|\.{3,}|(?<=\s)s\.?\d|(?<=\d)\.\d9\b|(?<=\d)09\b|(?<=\d)9(?=\s*(?:\n|$))"""
    )
    private val dotLeaderPattern = Regex("""\.{3,}""")

    private val recognizerLock = Any()
    @Volatile
    private var sharedRecognizer: TextRecognizer? = null
    @Volatile
    private var sharedDevanagariRecognizer: TextRecognizer? = null

    private fun getRecognizer(): TextRecognizer = synchronized(recognizerLock) {
        sharedRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            sharedRecognizer = it
        }
    }

    private fun getDevanagariRecognizer(): TextRecognizer = synchronized(recognizerLock) {
        sharedDevanagariRecognizer ?: TextRecognition.getClient(
            DevanagariTextRecognizerOptions.Builder().build()
        ).also {
            sharedDevanagariRecognizer = it
        }
    }

    fun close() {
        synchronized(recognizerLock) {
            sharedRecognizer?.let { runCatching { it.close() } }
            sharedRecognizer = null
            sharedDevanagariRecognizer?.let { runCatching { it.close() } }
            sharedDevanagariRecognizer = null
        }
    }

    suspend fun recognize(
        bitmap: Bitmap,
        rotation: Int,
        onStage: (suspend (OcrPassStage) -> Unit)? = null
    ): LabelRecognition {
        val recognizer = getRecognizer()
        onStage?.invoke(OcrPassStage.READING)
        val original = recognizer.process(InputImage.fromBitmap(bitmap, rotation)).await()
        val originalParsed = NutritionLabelParser.parse(original)
        val maxEdge = maxOf(bitmap.width, bitmap.height)
        val heights = narrowCellHeights(original)

        var best: LabelRecognition = when {
            heights.size >= 3 && maxEdge <= MAX_RETRY_EDGE -> {
                onStage?.invoke(OcrPassStage.ENHANCING)
                val wide = scanScaled(recognizer, bitmap, rotation, 3f, 2f)
                val parsed = NutritionLabelParser.parse(wide)
                if (heights.count { it < 12 } < 3) {
                    LabelRecognition(parsed, wide.text)
                } else {
                    // Taller glyphs help with tightly spaced rows, but can hide individual cells.
                    val tall = scanScaled(recognizer, bitmap, rotation, 3f, 2.5f)
                    val dense = NutritionLabelParser.parse(tall)
                    val combined = dense.copy(nutrients = parsed.nutrients + dense.nutrients)
                    val chosenText = if (dense.nutrients.size >= parsed.nutrients.size) tall.text else wide.text
                    LabelRecognition(
                        label = combined,
                        text = chosenText,
                        debugTranscript = "${wide.text}\n--- Taller scan ---\n${tall.text}"
                    )
                }
            }
            maxEdge <= MAX_UNIFORM_RETRY_EDGE &&
                (condensedCellCount(original, bitmap.height) >= 3 || shouldRetryUniformUpscale(original, originalParsed)) -> {
                onStage?.invoke(OcrPassStage.ENHANCING)
                val widen = condensedCellCount(original, bitmap.height) >= 3 || dotLeaderPattern.containsMatchIn(original.text)
                val (hScale, vScale) = if (widen) 2.4f to 1.5f else 2f to 2f
                val upscaled = scanScaled(recognizer, bitmap, rotation, hScale, vScale)
                val upscaledParsed = NutritionLabelParser.parse(upscaled)
                val selection = selectBetterParse(original, originalParsed, upscaled, upscaledParsed)
                LabelRecognition(
                    label = selection.label,
                    text = selection.chosenText,
                    debugTranscript = "${original.text}\n--- Retry scan (${hScale}x${vScale}) ---\n${upscaled.text}"
                )
            }
            maxEdge > MAX_UNIFORM_RETRY_EDGE && rotation == 0 -> {
                tryRoiCropPass(recognizer, bitmap, original, originalParsed, onStage)
                    ?: LabelRecognition(originalParsed, original.text)
            }
            else -> LabelRecognition(originalParsed, original.text)
        }

        // Low-plausibility fallback: contrast stretch (with auto-inversion for light-on-dark labels).
        val bestReport = PlausibilityScorer.evaluate(best.label)
        if (bestReport.isLowPlausibility && rotation == 0) {
            onStage?.invoke(OcrPassStage.ENHANCING)
            best = tryEnhancementPass(recognizer, bitmap, best, bestReport)
        }

        // Optional Devanagari (Hindi) fallback only when the Latin pipeline found fewer than 2 nutrients.
        if (best.label.nutrients.size < 2) {
            best = tryDevanagariFallback(bitmap, rotation, best)
        }

        return best
    }

    private suspend fun tryEnhancementPass(
        recognizer: TextRecognizer,
        bitmap: Bitmap,
        currentBest: LabelRecognition,
        currentReport: com.example.nutritioninfo.scoring.PlausibilityReport
    ): LabelRecognition {
        val enhanced = withContext(Dispatchers.Default) {
            val invert = ImageEnhancer.isDarkBackground(bitmap)
            ImageEnhancer.toEnhancedGrayscale(bitmap, invert)
        }
        val enhancedText = try {
            recognizer.process(InputImage.fromBitmap(enhanced, 0)).await()
        } catch (_: Exception) {
            return currentBest
        } finally {
            enhanced.recycle()
        }
        val enhancedParsed = NutritionLabelParser.parse(enhancedText)
        val enhancedReport = PlausibilityScorer.evaluate(enhancedParsed)
        val currentGlitches = ocrGlitchPattern.findAll(currentBest.text.lowercase()).count()
        val enhancedGlitches = ocrGlitchPattern.findAll(enhancedText.text.lowercase()).count()
        val improves = when {
            enhancedParsed.nutrients.isEmpty() -> false
            enhancedReport.totalViolations < currentReport.totalViolations -> true
            enhancedReport.totalViolations > currentReport.totalViolations -> false
            enhancedParsed.nutrients.size > currentBest.label.nutrients.size -> true
            enhancedParsed.nutrients.size < currentBest.label.nutrients.size -> false
            else -> enhancedGlitches < currentGlitches
        }
        return if (improves) {
            LabelRecognition(
                label = enhancedParsed,
                text = enhancedText.text,
                debugTranscript = "${currentBest.debugTranscript}\n--- Enhanced scan ---\n${enhancedText.text}"
            )
        } else {
            currentBest
        }
    }

    private suspend fun tryDevanagariFallback(
        bitmap: Bitmap,
        rotation: Int,
        currentBest: LabelRecognition
    ): LabelRecognition {
        val devText = runCatching {
            val devRecognizer = getDevanagariRecognizer()
            devRecognizer.process(InputImage.fromBitmap(bitmap, rotation)).await()
        }.getOrNull() ?: return currentBest

        val devParsed = NutritionLabelParser.parse(devText)
        val curReport = PlausibilityScorer.evaluate(currentBest.label)
        val devReport = PlausibilityScorer.evaluate(devParsed)
        return if (devParsed.nutrients.size > currentBest.label.nutrients.size ||
            (devParsed.nutrients.size == currentBest.label.nutrients.size && devReport.score > curReport.score)
        ) {
            LabelRecognition(
                label = devParsed,
                text = devText.text,
                debugTranscript = "${currentBest.debugTranscript}\n--- Devanagari scan ---\n${devText.text}"
            )
        } else {
            currentBest
        }
    }

    private suspend fun scanScaled(
        recognizer: TextRecognizer,
        bitmap: Bitmap,
        rotation: Int,
        horizontalScale: Float,
        verticalScale: Float
    ): Text {
        val scaled = withContext(Dispatchers.Default) {
            val sideways = rotation == 90 || rotation == 270
            val width = if (sideways) (bitmap.width * verticalScale).toInt() else (bitmap.width * horizontalScale).toInt()
            val height = if (sideways) (bitmap.height * horizontalScale).toInt() else (bitmap.height * verticalScale).toInt()
            bitmap.scale(width.coerceAtLeast(1), height.coerceAtLeast(1))
        }
        return try {
            recognizer.process(InputImage.fromBitmap(scaled, rotation)).await()
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private suspend fun tryRoiCropPass(
        recognizer: TextRecognizer,
        bitmap: Bitmap,
        original: Text,
        originalParsed: ParsedLabel,
        onStage: (suspend (OcrPassStage) -> Unit)?
    ): LabelRecognition? {
        val roiInfo = detectLabelRoi(original, bitmap.width, bitmap.height) ?: return null
        val origPlausibility = PlausibilityScorer.evaluate(originalParsed)
        val glyphsAreSmall = roiInfo.medianLineHeight < 20f
        if (!glyphsAreSmall && !origPlausibility.isLowPlausibility) return null

        val scale = (TARGET_ROI_LINE_PX / roiInfo.medianLineHeight.coerceAtLeast(6f)).coerceIn(1.0f, 3.5f)
        val roiW = roiInfo.bounds.width()
        val roiH = roiInfo.bounds.height()
        // Only crop if ROI actually narrows the frame or meaningfully upscales small glyphs.
        if (roiW >= bitmap.width * 0.9 && roiH >= bitmap.height * 0.9 && scale <= 1.15f) return null

        onStage?.invoke(OcrPassStage.ENHANCING)
        val cropped = withContext(Dispatchers.Default) {
            val rawCrop = Bitmap.createBitmap(
                bitmap,
                roiInfo.bounds.left,
                roiInfo.bounds.top,
                roiW,
                roiH
            )
            val clampedScale = minOf(
                scale,
                MAX_ROI_OUTPUT_EDGE.toFloat() / maxOf(roiW, roiH).coerceAtLeast(1)
            ).coerceAtLeast(1f)
            if (clampedScale > 1.05f) {
                val resized = rawCrop.scale(
                    (roiW * clampedScale).toInt().coerceAtLeast(1),
                    (roiH * clampedScale).toInt().coerceAtLeast(1)
                )
                rawCrop.recycle()
                resized
            } else {
                rawCrop
            }
        }
        val roiText = try {
            recognizer.process(InputImage.fromBitmap(cropped, 0)).await()
        } finally {
            cropped.recycle()
        }
        val roiParsed = NutritionLabelParser.parse(roiText)
        val selection = selectBetterParse(original, originalParsed, roiText, roiParsed)
        return LabelRecognition(
            label = selection.label,
            text = selection.chosenText,
            debugTranscript = "${original.text}\n--- ROI crop scan ---\n${roiText.text}"
        )
    }

    private data class RoiInfo(val bounds: Rect, val medianLineHeight: Float)

    private fun detectLabelRoi(text: Text, imageWidth: Int, imageHeight: Int): RoiInfo? {
        val allLines = text.textBlocks.flatMap { it.lines }
        val keywordLines = allLines.filter { line ->
            val box = line.boundingBox ?: return@filter false
            box.width() > 0 && box.height() > 0 &&
                labelMatcher.findIn(line.text.lowercase()).isNotEmpty()
        }
        if (keywordLines.size < 2) return null

        val kwTop = keywordLines.minOf { it.boundingBox!!.top }
        val kwBottom = keywordLines.maxOf { it.boundingBox!!.bottom }
        val kwHeights = keywordLines.map { it.boundingBox!!.height() }.sorted()
        val medianH = kwHeights[kwHeights.size / 2].toFloat()

        // Include lines horizontally aligned with the nutrient block (e.g. value columns and header).
        val verticalPad = (medianH * 3.5f).toInt()
        val bandTop = (kwTop - verticalPad).coerceAtLeast(0)
        val bandBottom = (kwBottom + verticalPad).coerceAtMost(imageHeight)

        val roiLines = allLines.filter { line ->
            val box = line.boundingBox ?: return@filter false
            box.centerY() in bandTop..bandBottom
        }
        if (roiLines.isEmpty()) return null

        val minX = roiLines.minOf { it.boundingBox!!.left }
        val maxX = roiLines.maxOf { it.boundingBox!!.right }
        val minY = roiLines.minOf { it.boundingBox!!.top }
        val maxY = roiLines.maxOf { it.boundingBox!!.bottom }
        val padX = ((maxX - minX) * 0.08f).toInt().coerceAtLeast(16)
        val padY = ((maxY - minY) * 0.08f).toInt().coerceAtLeast(16)

        val rect = Rect(
            (minX - padX).coerceAtLeast(0),
            (minY - padY).coerceAtLeast(0),
            (maxX + padX).coerceAtMost(imageWidth),
            (maxY + padY).coerceAtMost(imageHeight)
        )
        if (rect.width() < 32 || rect.height() < 32) return null
        return RoiInfo(rect, medianH)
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

    private data class ParseSelection(val label: ParsedLabel, val chosenText: String)

    private fun selectBetterParse(
        original: Text,
        originalParsed: ParsedLabel,
        upscaled: Text,
        upscaledParsed: ParsedLabel
    ): ParseSelection {
        val origCount = originalParsed.nutrients.size
        val upCount = upscaledParsed.nutrients.size
        val origReport = PlausibilityScorer.evaluate(originalParsed)
        val upReport = PlausibilityScorer.evaluate(upscaledParsed)

        val preferUpscaled: Boolean
        val base: ParsedLabel = when {
            upCount > origCount -> {
                preferUpscaled = true
                upscaledParsed.copy(nutrients = originalParsed.nutrients + upscaledParsed.nutrients)
            }
            origCount > upCount -> {
                preferUpscaled = false
                originalParsed.copy(nutrients = upscaledParsed.nutrients + originalParsed.nutrients)
            }
            else -> {
                if (upReport.hierarchyViolations != origReport.hierarchyViolations) {
                    preferUpscaled = upReport.hierarchyViolations < origReport.hierarchyViolations
                    if (preferUpscaled) upscaledParsed else originalParsed
                } else if (upReport.totalViolations != origReport.totalViolations) {
                    preferUpscaled = upReport.totalViolations < origReport.totalViolations
                    if (preferUpscaled) upscaledParsed else originalParsed
                } else {
                    val origGlitches = ocrGlitchPattern.findAll(original.text.lowercase()).count()
                    val upGlitches = ocrGlitchPattern.findAll(upscaled.text.lowercase()).count()
                    preferUpscaled = upGlitches <= origGlitches
                    if (preferUpscaled) upscaledParsed else originalParsed
                }
            }
        }
        // If the chosen parse still has a Carb < Sugars violation (e.g. dot leader clipped the
        // leading digit of Carbohydrate), prefer the other scan's Carbohydrate if it is consistent.
        val merged = base.nutrients.toMutableMap()
        val other = if (preferUpscaled) originalParsed.nutrients else upscaledParsed.nutrients
        val sugars = merged["Sugars"]?.value
        val carb = merged["Carbohydrate"]?.value
        val otherCarb = other["Carbohydrate"]
        if (sugars != null && carb != null && sugars > carb + 0.1 && otherCarb != null && otherCarb.value >= sugars - 0.1) {
            merged["Carbohydrate"] = otherCarb
        }
        return ParseSelection(
            label = base.copy(nutrients = merged),
            chosenText = if (preferUpscaled) upscaled.text else original.text
        )
    }

    // Scale-free detector for narrow/condensed nutrient label fonts (e.g. Kellogg's tables).
    private fun condensedCellCount(text: Text, imageHeight: Int): Int {
        val maxRelativeHeight = maxOf(26, (imageHeight * 0.045f).toInt())
        return text.textBlocks.flatMap { it.lines }.count { line ->
            val box = line.boundingBox ?: return@count false
            line.text.length >= 6 &&
                line.text.all { c -> c.isLetter() || c == ' ' } &&
                labelMatcher.findIn(line.text.lowercase()).isNotEmpty() &&
                box.height() in 8..maxRelativeHeight &&
                box.width().toFloat() / line.text.length < box.height() * 0.46f
        }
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
