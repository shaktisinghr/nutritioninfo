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

    fun recognize(bitmap: Bitmap, rotation: Int, executor: Executor): Task<LabelRecognition> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        fun scan(verticalScale: Float): Task<Text> {
            val sideways = rotation == 90 || rotation == 270
            val width = if (sideways) (bitmap.width * verticalScale).toInt() else bitmap.width * 3
            val height = if (sideways) bitmap.height * 3 else (bitmap.height * verticalScale).toInt()
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            return recognizer.process(InputImage.fromBitmap(scaled, rotation))
        }

        return recognizer.process(InputImage.fromBitmap(bitmap, rotation)).onSuccessTask(executor) { original ->
            val heights = narrowCellHeights(original)
            if (heights.size < 3 || maxOf(bitmap.width, bitmap.height) > MAX_RETRY_EDGE) {
                return@onSuccessTask Tasks.forResult(LabelRecognition(NutritionLabelParser.parse(original), original.text))
            }

            scan(2f).onSuccessTask(executor) { wide ->
                val parsed = NutritionLabelParser.parse(wide)
                if (heights.count { it < 12 } < 3) {
                    Tasks.forResult(LabelRecognition(parsed, wide.text))
                } else {
                    // Taller glyphs help with tightly spaced rows, but can hide individual cells.
                    scan(2.5f).onSuccessTask(executor) { tall ->
                        val dense = NutritionLabelParser.parse(tall)
                        val combined = dense.copy(nutrients = parsed.nutrients + dense.nutrients)
                        Tasks.forResult(LabelRecognition(combined, "${wide.text}\n--- Taller scan ---\n${tall.text}"))
                    }
                }
            }
        }.addOnCompleteListener { recognizer.close() }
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
