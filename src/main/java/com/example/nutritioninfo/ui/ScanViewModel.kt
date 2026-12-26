package com.example.nutritioninfo.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.nutritioninfo.BuildConfig
import com.example.nutritioninfo.GenAiAvailability
import com.example.nutritioninfo.GenAiDownloadState
import com.example.nutritioninfo.GenAiNutritionParser
import com.example.nutritioninfo.LabelRecognition
import com.example.nutritioninfo.NutrientData
import com.example.nutritioninfo.NutritionLabelOcr
import com.example.nutritioninfo.OcrPassStage
import com.example.nutritioninfo.ParsedLabel
import com.example.nutritioninfo.R
import com.example.nutritioninfo.data.ImageLoader
import com.example.nutritioninfo.data.LoadedImage
import com.example.nutritioninfo.data.ScanHistoryEntry
import com.example.nutritioninfo.data.ScanHistoryStore
import com.example.nutritioninfo.model.Nutrient
import com.example.nutritioninfo.model.NutrientSource
import com.example.nutritioninfo.scoring.FoodCategory
import com.example.nutritioninfo.scoring.NutriScoreCalculator
import com.example.nutritioninfo.scoring.PlausibilityScorer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal interface LabelAnalyzer {
    suspend fun load(input: ImageInput): LoadedImage
    suspend fun recognize(
        bitmap: Bitmap?,
        rotationDegrees: Int,
        onStage: suspend (OcrPassStage) -> Unit
    ): LabelRecognition
    suspend fun checkGenAiAvailability(): GenAiAvailability
    suspend fun warmupGenAi()
    suspend fun supplementWithGenAi(chosenText: String, base: ParsedLabel): ParsedLabel
    fun downloadGenAiModel() = kotlinx.coroutines.flow.emptyFlow<GenAiDownloadState>()
    fun close() {}
}

internal class AndroidLabelAnalyzer(
    private val application: Application,
    private val genAiParser: GenAiNutritionParser = GenAiNutritionParser()
) : LabelAnalyzer {

    override suspend fun load(input: ImageInput): LoadedImage = when (input) {
        is ImageInput.ContentUri -> ImageLoader.decodeUri(
            application.contentResolver,
            input.uri,
            sourceLabel = input.label
        )
        is ImageInput.SampleAsset -> ImageLoader.decodeAsset(application.assets, input.fileName)
        is ImageInput.InMemoryBitmap -> LoadedImage(input.bitmap, input.rotationDegrees, input.label)
    }

    override suspend fun recognize(
        bitmap: Bitmap?,
        rotationDegrees: Int,
        onStage: suspend (OcrPassStage) -> Unit
    ): LabelRecognition = NutritionLabelOcr.recognize(requireNotNull(bitmap), rotationDegrees, onStage)

    override suspend fun checkGenAiAvailability(): GenAiAvailability = genAiParser.checkAvailability()

    override suspend fun warmupGenAi() = genAiParser.warmup()

    override suspend fun supplementWithGenAi(chosenText: String, base: ParsedLabel): ParsedLabel =
        genAiParser.supplement(chosenText, base)

    override fun downloadGenAiModel() = genAiParser.downloadModel()

    override fun close() {
        genAiParser.close()
        NutritionLabelOcr.close()
    }
}

/**
 * State holder for the nutrition scanning flow.
 * Survives configuration changes, enforces a single in-flight job with cancellation and
 * request identity (preventing stale OCR/AI results from overwriting newer images),
 * and supports live nutrient edits, category overrides, history, and GenAI lifecycle.
 */
internal class ScanViewModel(
    private val analyzer: LabelAnalyzer,
    private val historyStore: ScanHistoryStore? = null,
    private val loadSampleAssets: (suspend () -> List<String>)? = null
) : ViewModel() {

    private val requestCounter = AtomicLong(0L)
    private var activeJob: Job? = null
    private var previewLoadJob: Job? = null
    private var aiDownloadJob: Job? = null
    private var lastInput: ImageInput? = null

    private val _uiState = MutableStateFlow<ScanUiState>(ScanUiState.Idle())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    private val _history = MutableStateFlow<List<ScanHistoryEntry>>(emptyList())
    val history: StateFlow<List<ScanHistoryEntry>> = _history.asStateFlow()

    private val _genAiAvailability = MutableStateFlow(GenAiAvailability.UNAVAILABLE)
    val genAiAvailability: StateFlow<GenAiAvailability> = _genAiAvailability.asStateFlow()

    private val _genAiDownloadState = MutableStateFlow<GenAiDownloadState?>(null)
    val genAiDownloadState: StateFlow<GenAiDownloadState?> = _genAiDownloadState.asStateFlow()

    // Debug-only sample asset browser state
    private val _sampleAssets = MutableStateFlow<List<String>>(emptyList())
    val sampleAssets: StateFlow<List<String>> = _sampleAssets.asStateFlow()

    private val _currentSampleIndex = MutableStateFlow(-1)
    val currentSampleIndex: StateFlow<Int> = _currentSampleIndex.asStateFlow()

    init {
        viewModelScope.launch {
            historyStore?.let { _history.value = it.loadHistory() }
        }
        viewModelScope.launch {
            val availability = analyzer.checkGenAiAvailability()
            _genAiAvailability.value = availability
            if (availability == GenAiAvailability.AVAILABLE) {
                analyzer.warmupGenAi()
            }
        }
        if (loadSampleAssets != null) {
            viewModelScope.launch {
                val assets = loadSampleAssets.invoke()
                _sampleAssets.value = assets
                if (assets.isNotEmpty()) {
                    selectSampleAt(0)
                }
            }
        }
    }

    fun selectSampleAt(index: Int) {
        val list = _sampleAssets.value
        if (list.isEmpty()) return
        val wrapped = ((index % list.size) + list.size) % list.size
        _currentSampleIndex.value = wrapped
        val fileName = list[wrapped]

        activeJob?.cancel()
        previewLoadJob?.cancel()
        previewLoadJob = viewModelScope.launch {
            runCatching { analyzer.load(ImageInput.SampleAsset(fileName)) }
                .onSuccess { loaded ->
                    _uiState.value = ScanUiState.Idle(
                        preview = loaded.bitmap,
                        sourceLabel = fileName
                    )
                }
        }
    }

    fun nextSample() {
        val list = _sampleAssets.value
        if (list.isEmpty()) return
        val next = if (_currentSampleIndex.value < 0) 0 else (_currentSampleIndex.value + 1) % list.size
        selectSampleAt(next)
    }

    fun previousSample() {
        val list = _sampleAssets.value
        if (list.isEmpty()) return
        val prev = if (_currentSampleIndex.value <= 0) list.size - 1 else _currentSampleIndex.value - 1
        selectSampleAt(prev)
    }

    fun analyzeCurrentSample() {
        val fileName = _sampleAssets.value.getOrNull(_currentSampleIndex.value) ?: return
        analyze(ImageInput.SampleAsset(fileName))
    }

    fun analyze(input: ImageInput) {
        lastInput = input
        activeJob?.cancel()
        previewLoadJob?.cancel()

        val requestId = requestCounter.incrementAndGet()
        val initialLabel = when (input) {
            is ImageInput.SampleAsset -> input.fileName
            is ImageInput.ContentUri -> input.label
            is ImageInput.InMemoryBitmap -> input.label
        }
        if (input !is ImageInput.SampleAsset) {
            _currentSampleIndex.value = -1
        }

        val existingPreview = when (val s = _uiState.value) {
            is ScanUiState.Idle -> if (s.sourceLabel == initialLabel) s.preview else null
            is ScanUiState.Result -> if (s.sourceLabel == initialLabel) s.preview else null
            else -> null
        }

        _uiState.value = ScanUiState.Processing(
            requestId = requestId,
            stage = ProcessingStage.LOADING_IMAGE,
            preview = existingPreview,
            sourceLabel = initialLabel
        )

        activeJob = viewModelScope.launch {
            var loadedBitmap: Bitmap? = existingPreview
            try {
                val loaded = analyzer.load(input)
                loadedBitmap = loaded.bitmap
                if (!isLatestRequest(requestId)) return@launch

                _uiState.value = ScanUiState.Processing(
                    requestId = requestId,
                    stage = ProcessingStage.READING,
                    preview = loaded.bitmap,
                    sourceLabel = loaded.sourceLabel
                )

                val recognition = analyzer.recognize(loaded.bitmap, loaded.rotationDegrees) { stage ->
                    if (!isLatestRequest(requestId)) return@recognize
                    val uiStage = when (stage) {
                        OcrPassStage.READING -> ProcessingStage.READING
                        OcrPassStage.ENHANCING -> ProcessingStage.ENHANCING
                    }
                    _uiState.value = ScanUiState.Processing(
                        requestId = requestId,
                        stage = uiStage,
                        preview = loaded.bitmap,
                        sourceLabel = loaded.sourceLabel
                    )
                }
                if (!isLatestRequest(requestId)) return@launch

                val shouldRunAi = recognition.text.isNotBlank() &&
                    GenAiNutritionParser.shouldInvoke(recognition.label) &&
                    _genAiAvailability.value == GenAiAvailability.AVAILABLE

                val initialResult = buildResultState(
                    requestId = requestId,
                    preview = loaded.bitmap,
                    sourceLabel = loaded.sourceLabel,
                    label = recognition.label,
                    categoryOverride = null,
                    aiRefined = false,
                    aiInProgress = shouldRunAi
                )
                _uiState.value = initialResult

                var finalResult = initialResult
                if (shouldRunAi) {
                    val supplemented = analyzer.supplementWithGenAi(recognition.text, recognition.label)
                    if (!isLatestRequest(requestId)) return@launch

                    val changed = supplemented.nutrients != recognition.label.nutrients
                    finalResult = buildResultState(
                        requestId = requestId,
                        preview = loaded.bitmap,
                        sourceLabel = loaded.sourceLabel,
                        label = supplemented,
                        categoryOverride = null,
                        aiRefined = changed,
                        aiInProgress = false
                    )
                    _uiState.value = finalResult
                }

                if (finalResult.label.nutrients.isNotEmpty() && historyStore != null) {
                    val title = loaded.sourceLabel ?: "Scanned label"
                    _history.value = historyStore.saveEntry(title, finalResult.label, finalResult.score)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isLatestRequest(requestId)) return@launch
                _uiState.value = ScanUiState.Error(
                    requestId = requestId,
                    messageRes = R.string.recognition_failed,
                    preview = loadedBitmap,
                    sourceLabel = initialLabel,
                    canRetry = lastInput != null
                )
            }
        }
    }

    fun retryLast() {
        lastInput?.let { analyze(it) }
    }

    fun editNutrient(nutrient: Nutrient, newValue: Double?) {
        val current = _uiState.value as? ScanUiState.Result ?: return
        val updatedMap = current.label.nutrients.toMutableMap()
        if (newValue == null) {
            updatedMap.remove(nutrient.displayName)
        } else {
            updatedMap[nutrient.displayName] = NutrientData(
                name = nutrient.displayName,
                value = newValue,
                unit = nutrient.unit.symbol,
                source = NutrientSource.USER_EDITED,
                confidence = 1.0f
            )
            // Keep Salt and Sodium in sync when user edits Salt directly.
            if (nutrient == Nutrient.SALT) {
                updatedMap[Nutrient.SODIUM.displayName] = NutrientData(
                    name = Nutrient.SODIUM.displayName,
                    value = newValue * 400.0,
                    unit = Nutrient.SODIUM.unit.symbol,
                    source = NutrientSource.USER_EDITED,
                    confidence = 1.0f
                )
            }
        }
        val updatedLabel = current.label.copy(nutrients = updatedMap)
        val override = if (current.categoryOverridden) current.effectiveCategory else null
        val fvlOverride = if (current.fruitVegOverridden) current.effectiveFruitVegPercent else null
        _uiState.value = buildResultState(
            requestId = current.requestId,
            preview = current.preview,
            sourceLabel = current.sourceLabel,
            label = updatedLabel,
            categoryOverride = override,
            fruitVegOverride = fvlOverride,
            aiRefined = current.aiRefined,
            aiInProgress = current.aiInProgress
        )
    }

    fun setCategoryOverride(category: FoodCategory) {
        val current = _uiState.value as? ScanUiState.Result ?: return
        val fvlOverride = if (current.fruitVegOverridden) current.effectiveFruitVegPercent else null
        _uiState.value = buildResultState(
            requestId = current.requestId,
            preview = current.preview,
            sourceLabel = current.sourceLabel,
            label = current.label,
            categoryOverride = category,
            fruitVegOverride = fvlOverride,
            aiRefined = current.aiRefined,
            aiInProgress = current.aiInProgress
        )
    }

    fun setFruitVegPercent(percent: Double?) {
        val current = _uiState.value as? ScanUiState.Result ?: return
        val override = if (current.categoryOverridden) current.effectiveCategory else null
        val clamped = percent?.coerceIn(0.0, 100.0)
        _uiState.value = buildResultState(
            requestId = current.requestId,
            preview = current.preview,
            sourceLabel = current.sourceLabel,
            label = current.label,
            categoryOverride = override,
            fruitVegOverride = clamped,
            aiRefined = current.aiRefined,
            aiInProgress = current.aiInProgress
        )
    }

    fun openHistoryEntry(entry: ScanHistoryEntry) {
        activeJob?.cancel()
        val requestId = requestCounter.incrementAndGet()
        _currentSampleIndex.value = -1
        _uiState.value = buildResultState(
            requestId = requestId,
            preview = null,
            sourceLabel = entry.title,
            label = entry.label,
            categoryOverride = null,
            aiRefined = entry.label.nutrients.values.any { it.source == NutrientSource.AI_SUGGESTED },
            aiInProgress = false
        )
    }

    fun clearHistory() {
        viewModelScope.launch {
            historyStore?.let { _history.value = it.clearHistory() }
        }
    }

    fun recordFeedback(isPositive: Boolean) {
        val current = _uiState.value as? ScanUiState.Result ?: return
        val source = current.sourceLabel ?: "scan"
        viewModelScope.launch {
            historyStore?.recordFeedback(source, isPositive, current.label)
        }
    }

    fun downloadGenAiModel() {
        if (aiDownloadJob?.isActive == true) return
        aiDownloadJob = viewModelScope.launch {
            analyzer.downloadGenAiModel().collect { state ->
                _genAiDownloadState.value = state
                if (state is GenAiDownloadState.Completed) {
                    _genAiAvailability.value = analyzer.checkGenAiAvailability()
                    if (_genAiAvailability.value == GenAiAvailability.AVAILABLE) {
                        analyzer.warmupGenAi()
                    }
                }
            }
        }
    }

    private fun isLatestRequest(requestId: Long): Boolean = requestCounter.get() == requestId

    private fun buildResultState(
        requestId: Long,
        preview: Bitmap?,
        sourceLabel: String?,
        label: ParsedLabel,
        categoryOverride: FoodCategory?,
        fruitVegOverride: Double? = null,
        aiRefined: Boolean,
        aiInProgress: Boolean
    ): ScanUiState.Result {
        val defaultCategory = if (label.isLiquid) FoodCategory.BEVERAGE else FoodCategory.GENERAL_FOOD
        val effectiveCategory = categoryOverride ?: defaultCategory
        val effectiveFvl = fruitVegOverride ?: label.detectedFruitVegPercent
        val score = NutriScoreCalculator.calculateFromMap(
            nutrients = label.nutrients,
            isLiquid = label.isLiquid,
            categoryOverride = effectiveCategory,
            fruitVegPercent = effectiveFvl
        )
        val plausibility = PlausibilityScorer.evaluate(label)
        return ScanUiState.Result(
            requestId = requestId,
            preview = preview,
            sourceLabel = sourceLabel,
            label = label,
            score = score,
            effectiveCategory = effectiveCategory,
            categoryOverridden = categoryOverride != null,
            plausibility = plausibility,
            effectiveFruitVegPercent = effectiveFvl,
            fruitVegOverridden = fruitVegOverride != null,
            aiRefined = aiRefined,
            aiInProgress = aiInProgress
        )
    }

    override fun onCleared() {
        super.onCleared()
        activeJob?.cancel()
        previewLoadJob?.cancel()
        aiDownloadJob?.cancel()
        analyzer.close()
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val sampleLoader: (suspend () -> List<String>)? = if (BuildConfig.DEBUG) {
                    { ImageLoader.listSampleAssets(application.assets) }
                } else {
                    null
                }
                return ScanViewModel(
                    analyzer = AndroidLabelAnalyzer(application),
                    historyStore = ScanHistoryStore(application.filesDir),
                    loadSampleAssets = sampleLoader
                ) as T
            }
        }
    }
}
