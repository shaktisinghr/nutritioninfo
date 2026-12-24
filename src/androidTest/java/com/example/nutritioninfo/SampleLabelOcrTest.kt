package com.example.nutritioninfo

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Runs ML Kit OCR on each bundled label and checks the parsed values against expected_results.json. */
@RunWith(Parameterized::class)
class SampleLabelOcrTest(private val fileName: String) {

    @Test
    fun parsedValuesMatchLabel() {
        val image = context.assets.open(fileName).use { BitmapFactory.decodeStream(it) }
        assertNotNull("Could not decode $fileName", image)

        val result = Tasks.await(NutritionLabelOcr.recognize(image, 0) { it.run() }, 60, TimeUnit.SECONDS)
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
            when {
                got == null -> problems += "$name: missing, expected ${format(want)} $unit"
                got.unit != unit -> problems += "$name: unit ${got.unit}, expected $unit"
                !matchesDisplayedValue(got.value, want) ->
                    problems += "$name: got ${format(got.value)} $unit, expected ${format(want)} $unit"
            }
        }
        for (name in upperBounds.keys()) {
            val max = upperBounds.getDouble(name)
            val got = parsed[name] ?: continue
            if (got.value > max + TOLERANCE) problems += "$name: got ${format(got.value)} ${got.unit}, expected at most ${format(max)}"
        }
        val known = exact.keys().asSequence().toSet() + upperBounds.keys().asSequence().toSet()
        (parsed.keys - known).sorted().forEach {
            val got = parsed.getValue(it)
            problems += "$it: not on the label, but parsed as ${format(got.value)} ${got.unit}"
        }

        if (problems.isNotEmpty()) {
            fail("$fileName:\n  " + problems.joinToString("\n  ") + "\n--- ML Kit text ---\n${result.text}")
        }
    }

    companion object {
        private const val EXPECTED_RESULTS = "expected_results.json"
        // The app shows one decimal place, so values that display the same count as a match.
        private const val TOLERANCE = 0.05 + 1e-9

        private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
        private val expected by lazy {
            JSONObject(context.assets.open(EXPECTED_RESULTS).bufferedReader().use { it.readText() })
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun images(): List<String> {
            val bundled = context.assets.list("").orEmpty().filter {
                it.lowercase(Locale.ROOT).let { name -> name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") }
            }.toSet()
            val listed = expected.getJSONObject("images").keys().asSequence().toSet()
            check(bundled == listed) {
                "Images in assets and $EXPECTED_RESULTS differ. Missing expectations: ${bundled - listed}; missing images: ${listed - bundled}"
            }
            return listed.sorted()
        }

        private fun matchesDisplayedValue(actual: Double, expected: Double) = abs(actual - expected) <= TOLERANCE

        private fun format(value: Double) = "%.2f".format(Locale.ROOT, value).trimEnd('0').trimEnd('.')
    }
}
