package com.example.nutritioninfo

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Runs ML Kit OCR on each bundled sample label in `samples/` (wired into androidTest assets)
 * and checks parsed values against expected_results.json while recording per-nutrient metrics.
 */
@RunWith(Parameterized::class)
class SampleLabelOcrTest(private val fileName: String) {

    @Test
    fun parsedValuesMatchLabel() {
        val image = testContext.assets.open(fileName).use { BitmapFactory.decodeStream(it) }
        assertNotNull("Could not decode $fileName", image)

        val result = runBlocking { NutritionLabelOcr.recognize(image, 0) }
        val parsed = result.label.nutrients

        val entry = expected.getJSONObject("images").getJSONObject(fileName)
        val units = expected.getJSONObject("units")
        val exact = entry.getJSONObject("nutrients")
        val upperBounds = entry.optJSONObject("upperBounds") ?: JSONObject()
        val problems = mutableListOf<String>()

        for (name in exact.keys()) {
            val want = exact.getDouble(name)
            val unit = units.getString(name)
            val got = parsed[name]
            val stats = nutrientMetrics.computeIfAbsent(name) { NutrientMetric() }
            stats.expectedCount++
            when {
                got == null -> {
                    problems += "$name: missing, expected ${format(want)} $unit"
                }
                got.unit != unit -> {
                    problems += "$name: unit ${got.unit}, expected $unit"
                }
                !matchesDisplayedValue(got.value, want) -> {
                    stats.presentCount++
                    stats.absErrorSum += abs(got.value - want)
                    problems += "$name: got ${format(got.value)} $unit, expected ${format(want)} $unit"
                }
                else -> {
                    stats.presentCount++
                    stats.exactMatchCount++
                    stats.absErrorSum += abs(got.value - want)
                }
            }
        }
        for (name in upperBounds.keys()) {
            val max = upperBounds.getDouble(name)
            val got = parsed[name] ?: continue
            if (got.value > max + TOLERANCE) {
                problems += "$name: got ${format(got.value)} ${got.unit}, expected at most ${format(max)}"
            }
        }
        val known = exact.keys().asSequence().toSet() + upperBounds.keys().asSequence().toSet()
        (parsed.keys - known).sorted().forEach {
            val got = parsed.getValue(it)
            problems += "$it: not on the label, but parsed as ${format(got.value)} ${got.unit}"
        }

        if (problems.isNotEmpty()) {
            fail(
                "$fileName:\n  " + problems.joinToString("\n  ") +
                    "\n--- ML Kit text ---\n${result.debugTranscript}"
            )
        }
    }

    private class NutrientMetric {
        var expectedCount: Int = 0
        var presentCount: Int = 0
        var exactMatchCount: Int = 0
        var absErrorSum: Double = 0.0
    }

    companion object {
        private const val TAG = "OcrMetrics"
        private const val EXPECTED_RESULTS = "expected_results.json"
        // The app shows one decimal place, so values that display the same count as a match.
        private const val TOLERANCE = 0.05 + 1e-9

        private val nutrientMetrics = ConcurrentHashMap<String, NutrientMetric>()

        // Samples live in androidTest assets (`samples/`), keeping the release APK free of test images.
        private val testContext get() = InstrumentationRegistry.getInstrumentation().context
        private val expected by lazy {
            JSONObject(testContext.assets.open(EXPECTED_RESULTS).bufferedReader().use { it.readText() })
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun images(): List<String> {
            val bundled = testContext.assets.list("").orEmpty().filter {
                it.lowercase(Locale.ROOT).let { name ->
                    name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png")
                }
            }.toSet()
            val listed = expected.getJSONObject("images").keys().asSequence().toSet()
            check(bundled == listed) {
                "Images in samples/ and $EXPECTED_RESULTS differ. Missing expectations: ${bundled - listed}; missing images: ${listed - bundled}"
            }
            return listed.sorted()
        }

        @JvmStatic
        @AfterClass
        fun logPerNutrientMetrics() {
            if (nutrientMetrics.isEmpty()) return
            val summary = buildString {
                appendLine("=== Per-Nutrient OCR Accuracy Summary ===")
                for (name in nutrientMetrics.keys.sorted()) {
                    val m = nutrientMetrics.getValue(name)
                    val pct = if (m.expectedCount > 0) 100.0 * m.exactMatchCount / m.expectedCount else 0.0
                    val mae = if (m.presentCount > 0) m.absErrorSum / m.presentCount else 0.0
                    appendLine(
                        String.format(
                            Locale.ROOT,
                            "  %-15s %2d/%-2d (%5.1f%%)  MAE=%.3f",
                            name, m.exactMatchCount, m.expectedCount, pct, mae
                        )
                    )
                }
            }
            Log.i(TAG, summary)
            NutritionLabelOcr.close()
        }

        private fun matchesDisplayedValue(actual: Double, expected: Double) = abs(actual - expected) <= TOLERANCE

        private fun format(value: Double) = "%.2f".format(Locale.ROOT, value).trimEnd('0').trimEnd('.')
    }
}
