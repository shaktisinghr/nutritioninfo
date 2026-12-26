package com.example.nutritioninfo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.nutritioninfo.data.ImageLoader
import com.example.nutritioninfo.databinding.ActivityMainBinding
import com.example.nutritioninfo.model.LabelBasis
import com.example.nutritioninfo.model.Nutrient
import com.example.nutritioninfo.scoring.FoodCategory
import com.example.nutritioninfo.scoring.NutriScoreGrade
import com.example.nutritioninfo.scoring.ScoreResult
import com.example.nutritioninfo.ui.ImageInput
import com.example.nutritioninfo.ui.NutrientRowAdapter
import com.example.nutritioninfo.ui.ProcessingStage
import com.example.nutritioninfo.ui.ScanUiState
import com.example.nutritioninfo.ui.ScanViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var viewBinding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var nutrientAdapter: NutrientRowAdapter

    private val viewModel: ScanViewModel by viewModels {
        ScanViewModel.factory(application)
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var cameraModeActive = false
    private var torchEnabled = false
    private var updatingCategoryChips = false

    private val documentScannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val pageUri = scanResult?.pages?.firstOrNull()?.imageUri
            if (pageUri != null) {
                closeCameraMode()
                viewModel.analyze(ImageInput.ContentUri(pageUri))
            }
        }
    }

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            closeCameraMode()
            viewModel.analyze(ImageInput.ContentUri(uri))
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openCameraMode()
        } else {
            // Never close the app on denial; Document Scanner and Photo Picker still work.
            Snackbar.make(
                viewBinding.rootCoordinator,
                R.string.camera_permission_denied,
                Snackbar.LENGTH_LONG
            )
                .setAction(R.string.choose_photo) { launchPhotoPicker() }
                .show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        applyWindowInsets()
        setupToolbar()
        setupRecyclerView()
        setupActions()
        setupCameraPreviewInteractions()
        observeViewModel()
    }

    private fun applyWindowInsets() {
        val initialToolbarTop = viewBinding.topAppBar.paddingTop
        val initialRootLeft = viewBinding.rootCoordinator.paddingLeft
        val initialRootRight = viewBinding.rootCoordinator.paddingRight
        val initialRootBottom = viewBinding.rootCoordinator.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(viewBinding.rootCoordinator) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            viewBinding.topAppBar.updatePadding(top = initialToolbarTop + bars.top)
            view.updatePadding(
                left = initialRootLeft + bars.left,
                right = initialRootRight + bars.right,
                bottom = initialRootBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupToolbar() {
        viewBinding.topAppBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_history -> {
                    showHistoryDialog()
                    true
                }
                R.id.action_camera -> {
                    requestCameraMode()
                    true
                }
                R.id.action_download_ai -> {
                    viewModel.downloadGenAiModel()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupRecyclerView() {
        nutrientAdapter = NutrientRowAdapter { nutrient, data ->
            showEditNutrientDialog(nutrient, data.value)
        }
        viewBinding.nutrientsRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = nutrientAdapter
            addItemDecoration(DividerItemDecoration(this@MainActivity, DividerItemDecoration.VERTICAL))
        }
    }

    private fun setupActions() {
        viewBinding.scanLabelButton.setOnClickListener { startDocumentScan() }
        viewBinding.choosePhotoButton.setOnClickListener { launchPhotoPicker() }

        viewBinding.capturePhotoButton.setOnClickListener { takePhoto() }
        viewBinding.torchButton.setOnClickListener { toggleTorch() }
        viewBinding.closeCameraButton.setOnClickListener { closeCameraMode() }

        viewBinding.addNutrientButton.setOnClickListener { showAddNutrientPickerDialog() }
        viewBinding.fvlPercentButton.setOnClickListener { showFruitVegPercentDialog() }

        viewBinding.categoryChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (updatingCategoryChips) return@setOnCheckedStateChangeListener
            val selected = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val category = when (selected) {
                R.id.chipBeverage -> FoodCategory.BEVERAGE
                R.id.chipCheese -> FoodCategory.CHEESE
                R.id.chipFatsOils -> FoodCategory.FATS_OILS_NUTS
                else -> FoodCategory.GENERAL_FOOD
            }
            viewModel.setCategoryOverride(category)
        }

        // Debug-only sample browser controls
        if (BuildConfig.DEBUG) {
            viewBinding.prevAssetButton.setOnClickListener {
                closeCameraMode()
                viewModel.previousSample()
            }
            viewBinding.nextAssetButton.setOnClickListener {
                closeCameraMode()
                viewModel.nextSample()
            }
            viewBinding.analyzeSampleButton.setOnClickListener {
                closeCameraMode()
                viewModel.analyzeCurrentSample()
            }
            viewBinding.thumbsUpButton.setOnClickListener {
                viewModel.recordFeedback(isPositive = true)
                Snackbar.make(viewBinding.rootCoordinator, R.string.feedback_recorded_up, Snackbar.LENGTH_SHORT).show()
            }
            viewBinding.thumbsDownButton.setOnClickListener {
                viewModel.recordFeedback(isPositive = false)
                Snackbar.make(viewBinding.rootCoordinator, R.string.feedback_recorded_down, Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCameraPreviewInteractions() {
        viewBinding.cameraPreviewView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val camera = boundCamera ?: return@setOnTouchListener false
                val point = viewBinding.cameraPreviewView.meteringPointFactory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(point).build()
                camera.cameraControl.startFocusAndMetering(action)
                view.performClick()
                return@setOnTouchListener true
            }
            true
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> renderState(state) }
                }
                launch {
                    viewModel.sampleAssets.collect { updateDebugSampleBar() }
                }
                launch {
                    viewModel.currentSampleIndex.collect { updateDebugSampleBar() }
                }
                launch {
                    viewModel.genAiAvailability.collect { availability ->
                        val item = viewBinding.topAppBar.menu.findItem(R.id.action_download_ai)
                        item?.isVisible = availability == GenAiAvailability.DOWNLOADABLE
                    }
                }
                launch {
                    viewModel.genAiDownloadState.collect { downloadState ->
                        when (downloadState) {
                            is GenAiDownloadState.Started -> Snackbar.make(
                                viewBinding.rootCoordinator,
                                R.string.ai_download_started,
                                Snackbar.LENGTH_SHORT
                            ).show()
                            is GenAiDownloadState.Completed -> Snackbar.make(
                                viewBinding.rootCoordinator,
                                R.string.ai_download_completed,
                                Snackbar.LENGTH_SHORT
                            ).show()
                            is GenAiDownloadState.Failed -> Snackbar.make(
                                viewBinding.rootCoordinator,
                                R.string.ai_download_failed,
                                Snackbar.LENGTH_LONG
                            ).show()
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    private fun updateDebugSampleBar() {
        val assets = viewModel.sampleAssets.value
        val index = viewModel.currentSampleIndex.value
        if (!BuildConfig.DEBUG || assets.isEmpty()) {
            viewBinding.debugSampleBar.visibility = View.GONE
            return
        }
        viewBinding.debugSampleBar.visibility = View.VISIBLE
        val fileName = assets.getOrNull(index)
        viewBinding.debugSampleNameText.text = if (fileName != null) {
            "Sample ${index + 1}/${assets.size}: $fileName"
        } else {
            "${assets.size} bundled samples available"
        }
    }

    private fun renderState(state: ScanUiState) {
        val isBusy = state is ScanUiState.Processing
        viewBinding.scanLabelButton.isEnabled = !isBusy
        viewBinding.choosePhotoButton.isEnabled = !isBusy
        viewBinding.analyzeSampleButton.isEnabled = !isBusy
        viewBinding.capturePhotoButton.isEnabled = !isBusy

        viewBinding.progressIndicator.visibility = if (isBusy) View.VISIBLE else View.GONE
        viewBinding.stageTextView.visibility = if (isBusy) View.VISIBLE else View.GONE

        if (state is ScanUiState.Processing) {
            val stageRes = when (state.stage) {
                ProcessingStage.LOADING_IMAGE -> R.string.stage_loading_image
                ProcessingStage.READING -> R.string.stage_reading_label
                ProcessingStage.ENHANCING -> R.string.stage_enhancing_label
                ProcessingStage.AI_ASSIST -> R.string.stage_ai_assist
            }
            viewBinding.stageTextView.setText(stageRes)
        }

        val previewBitmap = when (state) {
            is ScanUiState.Idle -> state.preview
            is ScanUiState.Processing -> state.preview
            is ScanUiState.Result -> state.preview
            is ScanUiState.Error -> state.preview
        }

        if (!cameraModeActive) {
            if (previewBitmap != null) {
                viewBinding.labelImageView.setImageBitmap(previewBitmap)
                viewBinding.labelImageView.visibility = View.VISIBLE
                viewBinding.emptyPlaceholderText.visibility = View.GONE
            } else {
                viewBinding.labelImageView.setImageDrawable(null)
                viewBinding.labelImageView.visibility = View.GONE
                viewBinding.emptyPlaceholderText.visibility = View.VISIBLE
            }
        }

        when (state) {
            is ScanUiState.Idle -> {
                viewBinding.scoreCard.visibility = View.GONE
                viewBinding.basisTextView.visibility = View.GONE
                viewBinding.aiStatusChip.visibility = View.GONE
                viewBinding.addNutrientButton.visibility = View.GONE
                viewBinding.emptyResultsText.visibility = View.GONE
                nutrientAdapter.submitList(emptyList())
            }
            is ScanUiState.Processing -> {
                // Keep previous results hidden while a new scan is in flight.
                viewBinding.emptyResultsText.visibility = View.GONE
            }
            is ScanUiState.Result -> {
                renderResult(state)
            }
            is ScanUiState.Error -> {
                viewBinding.scoreCard.visibility = View.GONE
                viewBinding.basisTextView.visibility = View.GONE
                viewBinding.aiStatusChip.visibility = View.GONE
                viewBinding.addNutrientButton.visibility = View.GONE
                nutrientAdapter.submitList(emptyList())
                viewBinding.emptyResultsText.visibility = View.VISIBLE
                viewBinding.emptyResultsText.setText(state.messageRes)

                val snackbar = Snackbar.make(
                    viewBinding.rootCoordinator,
                    state.messageRes,
                    Snackbar.LENGTH_LONG
                )
                if (state.canRetry) {
                    snackbar.setAction(R.string.retry) { viewModel.retryLast() }
                } else {
                    snackbar.setAction(R.string.choose_photo) { launchPhotoPicker() }
                }
                snackbar.show()
            }
        }
    }

    private fun renderResult(state: ScanUiState.Result) {
        val label = state.label
        val rows = NutrientRowAdapter.buildRows(label.nutrients, label.isLiquid)
        nutrientAdapter.submitList(rows)

        viewBinding.addNutrientButton.visibility = View.VISIBLE
        viewBinding.emptyResultsText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        if (rows.isEmpty()) {
            viewBinding.emptyResultsText.setText(R.string.no_nutritional_data_detected)
        }

        // Basis label
        viewBinding.basisTextView.visibility = View.VISIBLE
        viewBinding.basisTextView.text = when (label.basis) {
            LabelBasis.PER_100ML -> getString(R.string.basis_per_100ml)
            LabelBasis.PER_SERVING_SCALED -> {
                val servingStr = label.servingSizeGrams?.let {
                    String.format(Locale.getDefault(), "%.1f", it).trimEnd('0').trimEnd('.')
                } ?: "?"
                getString(R.string.basis_per_serving_scaled, servingStr)
            }
            LabelBasis.PER_100G -> getString(R.string.basis_per_100g)
        }

        // AI provenance / status chip
        when {
            state.aiInProgress -> {
                viewBinding.aiStatusChip.visibility = View.VISIBLE
                viewBinding.aiStatusChip.setText(R.string.ai_checking_banner)
                viewBinding.aiStatusChip.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.badge_ai_bg)
                )
            }
            state.aiRefined -> {
                viewBinding.aiStatusChip.visibility = View.VISIBLE
                viewBinding.aiStatusChip.setText(R.string.ai_assisted_banner)
                viewBinding.aiStatusChip.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.badge_ai_bg)
                )
            }
            else -> {
                viewBinding.aiStatusChip.visibility = View.GONE
            }
        }

        // Category toggle chips
        updatingCategoryChips = true
        viewBinding.chipFood.isChecked = state.effectiveCategory == FoodCategory.GENERAL_FOOD
        viewBinding.chipBeverage.isChecked = state.effectiveCategory == FoodCategory.BEVERAGE
        viewBinding.chipCheese.isChecked = state.effectiveCategory == FoodCategory.CHEESE
        viewBinding.chipFatsOils.isChecked = state.effectiveCategory == FoodCategory.FATS_OILS_NUTS
        updatingCategoryChips = false

        // Fruit / Veg / Legume % button text
        val fvl = state.effectiveFruitVegPercent
        viewBinding.fvlPercentButton.text = when {
            fvl == null -> getString(R.string.fvl_set_button)
            state.fruitVegOverridden -> getString(
                R.string.fvl_edited_format,
                String.format(Locale.getDefault(), "%.1f", fvl).trimEnd('0').trimEnd('.')
            )
            else -> getString(
                R.string.fvl_detected_format,
                String.format(Locale.getDefault(), "%.1f", fvl).trimEnd('0').trimEnd('.')
            )
        }

        // Score card
        viewBinding.scoreCard.visibility = View.VISIBLE
        renderScoreCard(state.score)
    }

    private fun renderScoreCard(scoreResult: ScoreResult) {
        val gradeViews = mapOf(
            NutriScoreGrade.A to viewBinding.gradeA,
            NutriScoreGrade.B to viewBinding.gradeB,
            NutriScoreGrade.C to viewBinding.gradeC,
            NutriScoreGrade.D to viewBinding.gradeD,
            NutriScoreGrade.E to viewBinding.gradeE
        )

        when (scoreResult) {
            is ScoreResult.Computed -> {
                styleGradeStrip(gradeViews, activeGrade = scoreResult.grade)
                viewBinding.scoreSummaryText.visibility = View.VISIBLE
                viewBinding.scoreSummaryText.text = getString(
                    R.string.estimated_score_display,
                    scoreResult.grade.letter,
                    scoreResult.score
                )
                viewBinding.scoreCard.contentDescription = getString(
                    R.string.estimated_score_a11y,
                    scoreResult.grade.letter,
                    scoreResult.score
                )

                val parts = scoreResult.breakdown.map { component ->
                    when {
                        component.excludedByProteinCap -> "${component.label} (capped)"
                        component.points > 0 -> "${component.label} +${component.points}"
                        else -> "${component.label} ${component.points}"
                    }
                }
                val breakdownLine = buildString {
                    append(parts.joinToString(" · "))
                    if (scoreResult.proteinCapped) {
                        if (isNotEmpty()) append("\n")
                        val capNoteRes = if (scoreResult.category == FoodCategory.FATS_OILS_NUTS) {
                            R.string.score_protein_capped_fats_note
                        } else {
                            R.string.score_protein_capped_note
                        }
                        append(getString(capNoteRes))
                    }
                }
                viewBinding.scoreBreakdownText.visibility = if (breakdownLine.isNotEmpty()) View.VISIBLE else View.GONE
                viewBinding.scoreBreakdownText.text = breakdownLine
                viewBinding.insufficientDataText.visibility = View.GONE
                viewBinding.scoreDisclaimerText.visibility = if (scoreResult.excludesFruitVegContent) View.VISIBLE else View.GONE
            }
            is ScoreResult.InsufficientData -> {
                styleGradeStrip(gradeViews, activeGrade = null)
                viewBinding.scoreSummaryText.visibility = View.GONE
                viewBinding.scoreBreakdownText.visibility = View.GONE
                viewBinding.scoreDisclaimerText.visibility = View.GONE
                viewBinding.insufficientDataText.visibility = View.VISIBLE

                val missingNames = scoreResult.missingNutrients.joinToString(", ") {
                    NutrientRowAdapter.localizedName(this, it)
                }
                val message = getString(R.string.estimated_score_insufficient, missingNames)
                viewBinding.insufficientDataText.text = message
                viewBinding.scoreCard.contentDescription = message
            }
        }
    }

    private fun styleGradeStrip(
        gradeViews: Map<NutriScoreGrade, TextView>,
        activeGrade: NutriScoreGrade?
    ) {
        val inactiveBg = ContextCompat.getColor(this, R.color.nutri_score_inactive_bg)
        val darkText = ContextCompat.getColor(this, R.color.nutri_score_text_dark)
        val lightText = ContextCompat.getColor(this, R.color.nutri_score_text_light)

        for ((grade, view) in gradeViews) {
            val isActive = grade == activeGrade
            if (isActive) {
                val bgColorRes = when (grade) {
                    NutriScoreGrade.A -> R.color.nutri_score_a
                    NutriScoreGrade.B -> R.color.nutri_score_b
                    NutriScoreGrade.C -> R.color.nutri_score_c
                    NutriScoreGrade.D -> R.color.nutri_score_d
                    NutriScoreGrade.E -> R.color.nutri_score_e
                }
                // WCAG AA contrast: dark text on B, C, D; light text on A, E.
                val textColor = when (grade) {
                    NutriScoreGrade.A, NutriScoreGrade.E -> lightText
                    NutriScoreGrade.B, NutriScoreGrade.C, NutriScoreGrade.D -> darkText
                }
                view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgColorRes))
                view.setTextColor(textColor)
                view.alpha = 1.0f
                view.scaleX = 1.06f
                view.scaleY = 1.06f
            } else {
                view.backgroundTintList = ColorStateList.valueOf(inactiveBg)
                view.setTextColor(darkText)
                view.alpha = 0.45f
                view.scaleX = 1.0f
                view.scaleY = 1.0f
            }
        }
    }

    private fun startDocumentScan() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(1)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { intentSender ->
                documentScannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "ML Kit Document Scanner unavailable", e)
                }
                // Graceful fallback: never blindly capture a frame; let the user choose a photo or frame the camera.
                Snackbar.make(
                    viewBinding.rootCoordinator,
                    R.string.scanner_unavailable_fallback,
                    Snackbar.LENGTH_LONG
                )
                    .setAction(R.string.choose_photo) { launchPhotoPicker() }
                    .show()
            }
    }

    private fun launchPhotoPicker() {
        photoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    private fun requestCameraMode() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            openCameraMode()
        } else if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.open_camera)
                .setMessage(R.string.camera_permission_rationale)
                .setPositiveButton(R.string.camera_permission_grant) { _, _ ->
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun openCameraMode() {
        cameraModeActive = true
        torchEnabled = false
        viewBinding.cameraPreviewView.visibility = View.VISIBLE
        viewBinding.cameraControlsBar.visibility = View.VISIBLE
        viewBinding.labelImageView.visibility = View.GONE
        viewBinding.emptyPlaceholderText.visibility = View.GONE

        Snackbar.make(viewBinding.rootCoordinator, R.string.camera_frame_hint, Snackbar.LENGTH_SHORT).show()

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!cameraModeActive) return@addListener
            val provider = future.get()
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewBinding.cameraPreviewView.surfaceProvider)
            }
            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(resolutionSelector)
                .build()

            try {
                provider.unbindAll()
                boundCamera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
            } catch (exc: Exception) {
                if (BuildConfig.DEBUG) Log.e(TAG, "Camera binding failed", exc)
                closeCameraMode()
                Snackbar.make(viewBinding.rootCoordinator, R.string.recognition_failed, Snackbar.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun closeCameraMode() {
        if (!cameraModeActive) return
        cameraModeActive = false
        torchEnabled = false
        boundCamera?.cameraControl?.enableTorch(false)
        boundCamera = null
        imageCapture = null
        cameraProvider?.unbindAll()
        viewBinding.cameraPreviewView.visibility = View.GONE
        viewBinding.cameraControlsBar.visibility = View.GONE
        renderState(viewModel.uiState.value)
    }

    private fun toggleTorch() {
        val camera = boundCamera ?: return
        if (!camera.cameraInfo.hasFlashUnit()) return
        torchEnabled = !torchEnabled
        camera.cameraControl.enableTorch(torchEnabled)
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onError(exc: ImageCaptureException) {
                    if (BuildConfig.DEBUG) Log.e(TAG, "Photo capture failed: ${exc.message}", exc)
                    runOnUiThread {
                        Snackbar.make(
                            viewBinding.rootCoordinator,
                            R.string.recognition_failed,
                            Snackbar.LENGTH_LONG
                        ).show()
                    }
                }

                override fun onCaptureSuccess(imageProxy: ImageProxy) {
                    lifecycleScope.launch {
                        runCatching { ImageLoader.decodeImageProxy(imageProxy) }
                            .onSuccess { loaded ->
                                val bitmap = loaded.bitmap ?: return@onSuccess
                                closeCameraMode()
                                viewModel.analyze(
                                    ImageInput.InMemoryBitmap(bitmap, loaded.rotationDegrees)
                                )
                            }
                            .onFailure {
                                Snackbar.make(
                                    viewBinding.rootCoordinator,
                                    R.string.recognition_failed,
                                    Snackbar.LENGTH_LONG
                                ).show()
                            }
                    }
                }
            }
        )
    }

    private fun showFruitVegPercentDialog() {
        val currentResult = viewModel.uiState.value as? ScanUiState.Result ?: return
        val currentPct = currentResult.effectiveFruitVegPercent
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = getString(R.string.fvl_dialog_hint)
            if (currentPct != null) {
                setText(String.format(Locale.US, "%.1f", currentPct).trimEnd('0').trimEnd('.'))
                setSelection(text.length)
            }
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fvl_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val parsed = input.text.toString().trim().replace(',', '.').toDoubleOrNull()
                if (parsed != null && parsed in 0.0..100.0) {
                    viewModel.setFruitVegPercent(parsed)
                }
            }
            .setNegativeButton(R.string.cancel, null)

        if (currentPct != null) {
            builder.setNeutralButton(R.string.remove) { _, _ ->
                viewModel.setFruitVegPercent(null)
            }
        }
        builder.show()
    }

    private fun showEditNutrientDialog(nutrient: Nutrient, currentValue: Double?) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = getString(R.string.edit_nutrient_hint)
            if (currentValue != null) {
                setText(String.format(Locale.US, "%.1f", currentValue))
                setSelection(text.length)
            }
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val title = getString(
            R.string.edit_nutrient_title,
            NutrientRowAdapter.localizedName(this, nutrient),
            nutrient.unit.symbol
        )
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val parsed = input.text.toString().trim().replace(',', '.').toDoubleOrNull()
                if (parsed != null && parsed >= 0.0) {
                    viewModel.editNutrient(nutrient, parsed)
                }
            }
            .setNegativeButton(R.string.cancel, null)

        if (currentValue != null) {
            builder.setNeutralButton(R.string.remove) { _, _ ->
                viewModel.editNutrient(nutrient, null)
            }
        }
        builder.show()
    }

    private fun showAddNutrientPickerDialog() {
        val currentResult = viewModel.uiState.value as? ScanUiState.Result ?: return
        val nutrients = Nutrient.displayOrder
        val labels = nutrients.map { n ->
            val existing = currentResult.label.nutrients[n.displayName]
            val name = NutrientRowAdapter.localizedName(this, n)
            if (existing != null) {
                String.format(Locale.getDefault(), "%s (%.1f %s)", name, existing.value, existing.unit)
            } else {
                "$name (${n.unit.symbol})"
            }
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_nutrient_dialog_title)
            .setItems(labels) { _, which ->
                val chosen = nutrients[which]
                val existingVal = currentResult.label.nutrients[chosen.displayName]?.value
                showEditNutrientDialog(chosen, existingVal)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showHistoryDialog() {
        val entries = viewModel.history.value
        if (entries.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.history)
                .setMessage(R.string.history_empty)
                .setPositiveButton(R.string.close, null)
                .show()
            return
        }
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val items = entries.map { entry ->
            val grade = entry.gradeLetter?.let { "Grade $it" } ?: getString(R.string.history_no_grade)
            val dateStr = dateFormat.format(Date(entry.timestampMs))
            "${entry.title} — $grade\n$dateStr"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.history)
            .setItems(items) { _, which ->
                closeCameraMode()
                viewModel.openHistoryEntry(entries[which])
            }
            .setNeutralButton(R.string.clear_history) { _, _ -> viewModel.clearHistory() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    companion object {
        private const val TAG = "NutritionInfo"
    }
}
