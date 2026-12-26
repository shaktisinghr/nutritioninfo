package com.example.nutritioninfo.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.StringRes
import com.example.nutritioninfo.ParsedLabel
import com.example.nutritioninfo.scoring.FoodCategory
import com.example.nutritioninfo.scoring.PlausibilityReport
import com.example.nutritioninfo.scoring.ScoreResult

internal enum class ProcessingStage {
    LOADING_IMAGE,
    READING,
    ENHANCING,
    AI_ASSIST
}

internal sealed interface ImageInput {
    data class ContentUri(val uri: Uri, val label: String? = null) : ImageInput
    data class SampleAsset(val fileName: String) : ImageInput
    data class InMemoryBitmap(val bitmap: Bitmap, val rotationDegrees: Int = 0, val label: String? = null) : ImageInput
}

internal sealed interface ScanUiState {
    data class Idle(
        val preview: Bitmap? = null,
        val sourceLabel: String? = null
    ) : ScanUiState

    data class Processing(
        val requestId: Long,
        val stage: ProcessingStage,
        val preview: Bitmap?,
        val sourceLabel: String?
    ) : ScanUiState

    data class Result(
        val requestId: Long,
        val preview: Bitmap?,
        val sourceLabel: String?,
        val label: ParsedLabel,
        val score: ScoreResult,
        val effectiveCategory: FoodCategory,
        val categoryOverridden: Boolean,
        val plausibility: PlausibilityReport,
        val effectiveFruitVegPercent: Double? = null,
        val fruitVegOverridden: Boolean = false,
        val aiRefined: Boolean = false,
        val aiInProgress: Boolean = false
    ) : ScanUiState

    data class Error(
        val requestId: Long,
        @param:StringRes val messageRes: Int,
        val preview: Bitmap?,
        val sourceLabel: String?,
        val canRetry: Boolean
    ) : ScanUiState
}
