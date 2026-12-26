package com.example.nutritioninfo

import android.graphics.Bitmap
import com.example.nutritioninfo.data.LoadedImage
import com.example.nutritioninfo.data.ScanHistoryStore
import com.example.nutritioninfo.model.Nutrient
import com.example.nutritioninfo.model.NutrientSource
import com.example.nutritioninfo.scoring.FoodCategory
import com.example.nutritioninfo.scoring.ScoreResult
import com.example.nutritioninfo.ui.ImageInput
import com.example.nutritioninfo.ui.LabelAnalyzer
import com.example.nutritioninfo.ui.ScanUiState
import com.example.nutritioninfo.ui.ScanViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ScanViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun newerScanCancelsInFlightRequestSoStaleResultNeverOverwrites() = runTest {
        val firstGate = CompletableDeferred<LabelRecognition>()
        val secondGate = CompletableDeferred<LabelRecognition>()
        var callCount = 0

        val analyzer = object : LabelAnalyzer {
            override suspend fun load(input: ImageInput) = LoadedImage(
                bitmap = null,
                rotationDegrees = 0,
                sourceLabel = (input as ImageInput.SampleAsset).fileName
            )

            override suspend fun recognize(
                bitmap: Bitmap?,
                rotationDegrees: Int,
                onStage: suspend (OcrPassStage) -> Unit
            ): LabelRecognition {
                callCount++
                return if (callCount == 1) firstGate.await() else secondGate.await()
            }

            override suspend fun checkGenAiAvailability() = GenAiAvailability.UNAVAILABLE
            override suspend fun warmupGenAi() = Unit
            override suspend fun supplementWithGenAi(chosenText: String, base: ParsedLabel) = base
        }

        val vm = ScanViewModel(analyzer)
        vm.analyze(ImageInput.SampleAsset("first.png"))
        advanceUntilIdle()
        assertTrue(vm.uiState.value is ScanUiState.Processing)

        // Start a second scan while the first is still running
        vm.analyze(ImageInput.SampleAsset("second.png"))
        advanceUntilIdle()

        val secondLabel = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 200.0, "kcal"),
                "Sugars" to NutrientData("Sugars", 5.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 1.0, "g"),
                "Sodium" to NutrientData("Sodium", 100.0, "mg")
            ),
            isLiquid = false
        )
        secondGate.complete(LabelRecognition(secondLabel, "second"))
        advanceUntilIdle()

        // Complete the stale first gate afterwards — it must NOT overwrite the second result!
        val firstLabel = ParsedLabel(
            nutrients = mapOf("Energy" to NutrientData("Energy", 999.0, "kcal")),
            isLiquid = false
        )
        firstGate.complete(LabelRecognition(firstLabel, "first"))
        advanceUntilIdle()

        val state = vm.uiState.value as ScanUiState.Result
        assertEquals("second.png", state.sourceLabel)
        assertEquals(200.0, state.label.nutrients.getValue("Energy").value, 0.001)
    }

    @Test
    fun editNutrientAndCategoryOverrideRecomputeScoreLive() = runTest {
        val label = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 45.0, "kcal"),
                "Sugars" to NutrientData("Sugars", 10.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 0.0, "g")
                // Missing Sodium -> initially InsufficientData
            ),
            isLiquid = false
        )
        val analyzer = object : LabelAnalyzer {
            override suspend fun load(input: ImageInput) = LoadedImage(null, 0, "drink.png")
            override suspend fun recognize(
                bitmap: Bitmap?,
                rotationDegrees: Int,
                onStage: suspend (OcrPassStage) -> Unit
            ) = LabelRecognition(label, "text")
            override suspend fun checkGenAiAvailability() = GenAiAvailability.UNAVAILABLE
            override suspend fun warmupGenAi() = Unit
            override suspend fun supplementWithGenAi(chosenText: String, base: ParsedLabel) = base
        }

        val vm = ScanViewModel(analyzer)
        vm.analyze(ImageInput.SampleAsset("drink.png"))
        advanceUntilIdle()

        val initial = vm.uiState.value as ScanUiState.Result
        assertTrue(initial.score is ScoreResult.InsufficientData)

        // User fills in Sodium -> score computes immediately!
        vm.editNutrient(Nutrient.SODIUM, 5.0)
        val afterEdit = vm.uiState.value as ScanUiState.Result
        assertTrue(afterEdit.score is ScoreResult.Computed)
        assertEquals(NutrientSource.USER_EDITED, afterEdit.label.nutrients.getValue("Sodium").source)
        val foodScore = (afterEdit.score as ScoreResult.Computed).score

        // User switches category to Beverage -> score recomputes with beverage rules!
        vm.setCategoryOverride(FoodCategory.BEVERAGE)
        val beverageState = vm.uiState.value as ScanUiState.Result
        assertEquals(FoodCategory.BEVERAGE, beverageState.effectiveCategory)
        val beverageScore = (beverageState.score as ScoreResult.Computed).score
        assertTrue("Beverage score ($beverageScore) should differ from food score ($foodScore)", beverageScore > foodScore)
    }

    @Test
    fun scanHistoryStorePersistsAndReloadsEntries() = runTest {
        val store = ScanHistoryStore(tempFolder.newFolder("history"))
        val label = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 450.0, "kcal"),
                "Sugars" to NutrientData("Sugars", 10.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 2.0, "g"),
                "Sodium" to NutrientData("Sodium", 200.0, "mg")
            ),
            isLiquid = false
        )
        val score = com.example.nutritioninfo.scoring.NutriScoreCalculator.calculateFromMap(label.nutrients)
        store.saveEntry("Test Cereal", label, score)

        val loaded = store.loadHistory()
        assertEquals(1, loaded.size)
        assertEquals("Test Cereal", loaded.first().title)
        assertEquals(450.0, loaded.first().label.nutrients.getValue("Energy").value, 0.001)
    }

    @Test
    fun fruitVegOverrideAndFatsOilsCategoryRecomputeScoreLive() = runTest {
        val label = ParsedLabel(
            nutrients = mapOf(
                "Energy" to NutrientData("Energy", 884.0, "kcal"),
                "Fat" to NutrientData("Fat", 100.0, "g"),
                "Saturated Fat" to NutrientData("Saturated Fat", 14.0, "g"),
                "Sugars" to NutrientData("Sugars", 0.0, "g"),
                "Salt" to NutrientData("Salt", 0.0, "g")
            ),
            isLiquid = false
        )
        val analyzer = object : LabelAnalyzer {
            override suspend fun load(input: ImageInput) = LoadedImage(null, 0, "oil.png")
            override suspend fun recognize(
                bitmap: Bitmap?,
                rotationDegrees: Int,
                onStage: suspend (OcrPassStage) -> Unit
            ) = LabelRecognition(label, "text")
            override suspend fun checkGenAiAvailability() = GenAiAvailability.UNAVAILABLE
            override suspend fun warmupGenAi() = Unit
            override suspend fun supplementWithGenAi(chosenText: String, base: ParsedLabel) = base
        }

        val vm = ScanViewModel(analyzer)
        vm.analyze(ImageInput.SampleAsset("oil.png"))
        advanceUntilIdle()

        vm.setCategoryOverride(FoodCategory.FATS_OILS_NUTS)
        val beforeFvl = vm.uiState.value as ScanUiState.Result
        assertEquals(FoodCategory.FATS_OILS_NUTS, beforeFvl.effectiveCategory)
        val scoreBefore = beforeFvl.score as ScoreResult.Computed
        assertTrue(scoreBefore.excludesFruitVegContent)
        assertEquals(5, scoreBefore.score)

        vm.setFruitVegPercent(85.0)
        val afterFvl = vm.uiState.value as ScanUiState.Result
        assertEquals(85.0, afterFvl.effectiveFruitVegPercent!!, 0.001)
        assertTrue(afterFvl.fruitVegOverridden)
        val scoreAfter = afterFvl.score as ScoreResult.Computed
        assertEquals(0, scoreAfter.score)
        assertEquals(false, scoreAfter.excludesFruitVegContent)
    }
}
