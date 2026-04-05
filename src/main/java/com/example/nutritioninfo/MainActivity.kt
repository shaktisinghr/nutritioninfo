package com.example.nutritioninfo

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import com.example.nutritioninfo.databinding.ActivityMainBinding
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs

// Data class to hold parsed nutrient information
data class NutrientData(val name: String, val value: Double, val unit: String)

class MainActivity : AppCompatActivity() {

    private lateinit var viewBinding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null

    private var assetImages = listOf<String>()
    private var currentAssetIndex = 0

    private data class ValueWithPos(val value: Double, val centerX: Int, val indexInText: Int = -1)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        loadAssetImageList()

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(
                this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
        }

        viewBinding.recognizeTextButton.setOnClickListener {
            if (currentAssetIndex == -1 || assetImages.isEmpty()) {
                takePhoto()
            } else {
                processImageAsset(assetImages[currentAssetIndex])
            }
        }

        viewBinding.nextAssetButton.setOnClickListener {
            if (assetImages.isNotEmpty()) {
                currentAssetIndex = (currentAssetIndex + 1) % assetImages.size
                showAssetImage()
            }
        }

        viewBinding.prevAssetButton.setOnClickListener {
            if (assetImages.isNotEmpty()) {
                currentAssetIndex = if (currentAssetIndex <= 0) assetImages.size - 1 else currentAssetIndex - 1
                showAssetImage()
            }
        }

        viewBinding.thumbsUpButton.setOnClickListener {
            val fileName = assetImages.getOrNull(currentAssetIndex) ?: "camera"
            Log.i("AccuracyFeedback", "THUMBS_UP for $fileName")
            Toast.makeText(this, R.string.feedback_recorded_up, Toast.LENGTH_SHORT).show()
        }

        viewBinding.thumbsDownButton.setOnClickListener {
            val fileName = assetImages.getOrNull(currentAssetIndex) ?: "camera"
            Log.i("AccuracyFeedback", "THUMBS_DOWN for $fileName")
            Toast.makeText(this, R.string.feedback_recorded_down, Toast.LENGTH_SHORT).show()
        }

        if (assetImages.isNotEmpty()) {
            showAssetImage()
        } else {
            currentAssetIndex = -1
            viewBinding.testImageView.visibility = View.GONE
            viewBinding.cameraPreviewView.visibility = View.VISIBLE
        }
    }

    private fun loadAssetImageList() {
        try {
            val files = assets.list("") ?: emptyArray()
            assetImages = files.filter { 
                val lower = it.lowercase(Locale.ROOT)
                lower.endsWith(".jpg") || lower.endsWith(".png") || lower.endsWith(".jpeg")
            }.sorted()
            Log.d(TAG, "Found ${assetImages.size} assets: $assetImages")
        } catch (e: IOException) {
            Log.e(TAG, "Error listing assets", e)
        }
    }

    private fun showAssetImage() {
        if (assetImages.isEmpty() || currentAssetIndex < 0 || currentAssetIndex >= assetImages.size) {
            viewBinding.testImageView.visibility = View.GONE
            viewBinding.cameraPreviewView.visibility = View.VISIBLE
            return
        }

        val fileName = assetImages[currentAssetIndex]
        try {
            assets.open(fileName).use { inputStream ->
                val bitmap = BitmapFactory.decodeStream(inputStream)
                if (bitmap != null) {
                    viewBinding.testImageView.setImageBitmap(bitmap)
                    viewBinding.testImageView.visibility = View.VISIBLE
                    viewBinding.cameraPreviewView.visibility = View.GONE
                }
                
                viewBinding.recognizedTextView.text = getString(R.string.recognize_text_prompt)
                viewBinding.nutriScoreTextView.text = getString(R.string.nutri_score_display_format, "-")
                viewBinding.nutriScoreTextView.setBackgroundColor("#EEEEEE".toColorInt())
                viewBinding.nutriScoreTextView.setTextColor(Color.BLACK)
            }
        } catch (e: IOException) {
            Log.e(TAG, "Error opening $fileName", e)
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewBinding.cameraPreviewView.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder().build()
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageCapture)
            } catch(exc: Exception) {
                Log.e(TAG, "Use case binding failed", exc)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val imageCapture = imageCapture ?: return
        imageCapture.takePicture(
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Photo capture failed: ${exc.message}", exc)
                }

                override fun onCaptureSuccess(imageProxy: ImageProxy) {
                    val buffer: ByteBuffer = imageProxy.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val rotation = imageProxy.imageInfo.rotationDegrees
                    imageProxy.close()

                    if (bitmap != null) {
                        processImageForText(InputImage.fromBitmap(bitmap, rotation))
                    }
                }
            }
        )
    }
    
    private fun processImageForText(image: InputImage) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                processTextBlock(visionText)
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Recognition failed", e)
                Toast.makeText(this, R.string.recognition_failed, Toast.LENGTH_SHORT).show()
            }
    }

    private fun processImageAsset(fileName: String) {
        try {
            assets.open(fileName).use { inputStream ->
                val bitmap = BitmapFactory.decodeStream(inputStream)
                if (bitmap != null) {
                    processImageForText(InputImage.fromBitmap(bitmap, 0))
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Error processing asset", e)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (allPermissionsGranted()) startCamera()
            else {
                Toast.makeText(this, R.string.camera_permission_required, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun processTextBlock(result: com.google.mlkit.vision.text.Text) {
        val allLines = result.textBlocks.flatMap { it.lines }
        Log.d(TAG, "--- FULL OCR TEXT ---\n${result.text}")

        val keywords = linkedMapOf(
            "Energy" to listOf("energy", "kcal", "calories", "valor energético", "valor energetico"),
            "Saturated Fat" to listOf("(?<!trans[\\s\\-])saturated fat", "(?<!trans[\\s\\-])saturated[\\s\\-]fat", "\\bsaturates\\b", "grasas saturadas", "saturada"),
            "Trans Fat" to listOf("trans fat", "trans[\\s\\-]fat", "\\btrans\\b", "grasas trans"),
            "Fat" to listOf("total fat", "fat(?!\\s*saturated|\\s*trans|\\s*mono|\\s*poly)", "grasas totales", "grasas", "gordura"),
            "Sugars" to listOf("total sugars", "of which sugars", "azúcares", "azucares", "(?<!added[\\s\\-])sugars?"),
            "Added Sugars" to listOf("added sugars", "added sugar", "azúcares añadidos"),
            "Carbohydrate" to listOf("total carbohydrate", "carbohydrate(?!\\s*sugars)", "carbohydrates", "carbobydrate", "carbohydrate", "hidratos de carbono", "carbo"),
            "Protein" to listOf("protein", "proteínas", "proteina"),
            "Fibre" to listOf("fibre", "fiber", "fibra"),
            "Salt" to listOf("salt", "sal"),
            "Sodium" to listOf("sodium", "sodio")
        )

        // 1. Column and Serving Size Detection
        var x100: Int? = null
        var xServe: Int? = null
        var serveSize: Double? = null
        var isLiquid = false

        allLines.forEach { line ->
            val text = line.text.lowercase(Locale.ROOT)
            val centerX = line.boundingBox?.centerX() ?: 0
            
            val isPer = text.contains("per") || text.contains("/") || text.contains("pro") || text.contains("cada") || text.contains("por")
            val has100 = text.contains("100") || text.contains("10.0")
            
            val isNutrientLine = keywords.values.flatten().any { 
                Regex("\\b${it.replace("(?<!trans[\\s\\-])", "").replace("(?!\\s*saturated|\\s*trans|\\s*mono|\\s*poly)", "")}\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
            }

            if (has100 && (text.contains("g") || text.contains("ml") || isPer) && !isNutrientLine) {
                x100 = centerX
                if (text.contains("ml")) isLiquid = true
            }
            
            val isServeHeader = isPer && (text.contains("serve") || text.contains("portion") || text.contains("porç") || text.contains("porcion"))
            if (isServeHeader && !isNutrientLine) {
                xServe = centerX
            }
            
            if (text.contains("serve") || text.contains("portion") || text.contains("porç") || text.contains("porcion")) {
                val match = Regex("""(\d+[.,]\d+|\d+)\s*(g|ml)""").find(text)
                if (match != null && serveSize == null) {
                    serveSize = match.groupValues[1].replace(",", ".").toDoubleOrNull()
                    if (match.groupValues[2] == "ml") isLiquid = true
                }
            }
        }
        
        if (x100 != null && xServe != null && abs(x100 - xServe) < 50) {
            x100 = null
            xServe = null
        }

        if (serveSize == null) {
            val match = Regex("""serving size[^0-9]{0,20}(\d+[.,]\d+|\d+)\s*(g|ml)""").find(result.text.lowercase())
            if (match != null) {
                serveSize = match.groupValues[1].replace(",", ".").toDoubleOrNull()
                if (match.groupValues[2] == "ml") isLiquid = true
            }
        }

        // 2. Group Lines into Rows with a larger threshold for Image 1 alignment
        val rowHeight = 25
        val lineToRowIdx = allLines.associateWith { (it.boundingBox?.centerY() ?: 0) / rowHeight }
        val rows = allLines.groupBy { lineToRowIdx[it]!! }.toSortedMap()

        val parsedNutrients = mutableMapOf<String, NutrientData>()
        val numberRegex = Regex("""(?<![.,\d])(\d+[.,]\d+|\d+)(?![.,\d])(?!\s*%)""")

        for ((mainKey, aliases) in keywords) {
            rowSearch@for ((rowIndex, linesInRow) in rows) {
                val rowText = linesInRow.joinToString(" ") { it.text }
                val rowLower = rowText.lowercase()
                
                val matchingAlias = aliases.find { Regex("\\b$it\\b", RegexOption.IGNORE_CASE).containsMatchIn(rowLower) }
                if (matchingAlias != null) {
                    val aliasRegex = Regex(matchingAlias, RegexOption.IGNORE_CASE)
                    val aliasMatch = aliasRegex.find(rowLower)!!
                    val keywordEndIndexInRowText = aliasMatch.range.last
                    
                    val valuesInContext = mutableListOf<ValueWithPos>()
                    
                    fun extractFrom(lines: List<com.google.mlkit.vision.text.Text.Line>, textSource: String, indexOffset: Int) {
                        lines.forEach { line ->
                            numberRegex.findAll(line.text).forEach { match ->
                                val v = match.value.replace(",", ".").toDoubleOrNull() ?: return@forEach
                                if ((v == 100.0 || v == 10.0) && (line.text.contains("100") || line.text.contains("per") || line.text.contains("valor"))) return@forEach
                                
                                val startIdx = match.range.first
                                val relX = (startIdx + match.range.last) / 2.0 / line.text.length
                                val centerX = (line.boundingBox?.left ?: 0) + relX * (line.boundingBox?.width() ?: 0)
                                
                                val absIdx = indexOffset + textSource.indexOf(line.text) + startIdx
                                valuesInContext.add(ValueWithPos(v, centerX.toInt(), absIdx))
                            }
                        }
                    }

                    extractFrom(linesInRow, rowText, 0)
                    // Check next row for paragraph overflow (interleaved nutrients like Image 4)
                    rows[rowIndex + 1]?.let { extractFrom(it, it.joinToString(" ") { line -> line.text }, 1000) }

                    if (valuesInContext.isNotEmpty()) {
                        var v100: Double? = null
                        var vServe: Double? = null
                        
                        // Paragraph Logic: prioritize value immediately following the keyword
                        val valuesAfter = valuesInContext.filter { it.indexInText > keywordEndIndexInRowText }.sortedBy { it.indexInText }
                        val immediatelyAfter = valuesAfter.firstOrNull()
                        
                        val isParagraphMatch = immediatelyAfter != null && (
                            (immediatelyAfter.indexInText < 1000 && immediatelyAfter.indexInText - keywordEndIndexInRowText < 40) ||
                            (immediatelyAfter.indexInText >= 1000 && immediatelyAfter.indexInText < 1050)
                        )

                        if (isParagraphMatch) {
                            v100 = immediatelyAfter.value
                            Log.d(TAG, "Paragraph match for $mainKey: picked $v100")
                        } else if (x100 != null || xServe != null) {
                            if (x100 != null) v100 = valuesInContext.filter { it.indexInText < 1000 }.minByOrNull { abs(it.centerX - x100) }?.value
                            if (xServe != null) vServe = valuesInContext.filter { it.indexInText < 1000 }.minByOrNull { abs(it.centerX - xServe) }?.value
                        } else {
                            v100 = valuesInContext.first().value
                        }
                        
                        var finalVal = v100
                        if (finalVal == null && vServe != null && serveSize != null && serveSize > 0) {
                            finalVal = (vServe / serveSize) * 100.0
                        }
                        
                        if (finalVal != null) {
                            var v = finalVal
                            if (mainKey != "Energy" && mainKey != "Sodium" && v > 100.0) {
                                while (v > 100.0) v /= 10.0
                            }
                            if (mainKey == "Sodium" && v > 50000.0) {
                                while (v > 50000.0) v /= 10.0
                            }
                            if (mainKey == "Energy") {
                                if (rowLower.contains("kj") || (v > 1000.0 && !rowLower.contains("kcal"))) {
                                    v /= 4.184
                                }
                            }
                            parsedNutrients[mainKey] = NutrientData(mainKey, v, if (mainKey == "Energy") "kcal" else if (mainKey == "Sodium") "mg" else "g")
                            break@rowSearch
                        }
                    }
                }
            }
        }
        
        if (parsedNutrients.containsKey("Salt") && !parsedNutrients.containsKey("Sodium")) {
            parsedNutrients["Sodium"] = NutrientData("Sodium", parsedNutrients["Salt"]!!.value * 400.0, "mg")
        }

        val unitLabel = if (isLiquid) "100ml" else "100g"
        val formattedResult = StringBuilder()
        if (currentAssetIndex != -1) {
            formattedResult.append("FILE: ${assetImages[currentAssetIndex]}\n")
        }
        formattedResult.append("--- VALUES PER $unitLabel ---\n")
        
        val displayOrder = listOf("Energy", "Fat", "Saturated Fat", "Trans Fat", "Carbohydrate", "Sugars", "Added Sugars", "Protein", "Fibre", "Salt", "Sodium")
        displayOrder.forEach { key ->
            parsedNutrients[key]?.let { 
                formattedResult.append("${it.name}: ${"%.1f".format(it.value)} ${it.unit}\n")
            }
        }
        
        viewBinding.recognizedTextView.text = if (parsedNutrients.isEmpty()) getString(R.string.no_nutritional_data_detected) else formattedResult.toString().trim()
        val (_, grade) = calculateNutriScoreFromMap(parsedNutrients)
        displayNutriScore(grade)
    }

    private fun getEnergyPointsKJ(kj: Double?): Int = when { kj == null -> 0; kj > 3350 -> 10; kj > 3015 -> 9; kj > 2680 -> 8; kj > 2345 -> 7; kj > 2010 -> 6; kj > 1675 -> 5; kj > 1340 -> 4; kj > 1005 -> 3; kj > 670 -> 2; kj > 335 -> 1; else -> 0 }
    private fun getSugarPoints(g: Double?): Int = when { g == null -> 0; g > 45 -> 10; g > 40 -> 9; g > 36 -> 8; g > 31 -> 7; g > 27 -> 6; g > 22.5 -> 5; g > 18 -> 4; g > 13.5 -> 3; g > 9 -> 2; g > 4.5 -> 1; else -> 0 }
    private fun getSaturatedFatPoints(g: Double?): Int = when { g == null -> 0; g > 10 -> 10; g > 9 -> 9; g > 8 -> 8; g > 7 -> 7; g > 6 -> 5; g > 5 -> 5; g > 4 -> 4; g > 3 -> 3; g > 2 -> 2; g > 1 -> 1; else -> 0 }
    private fun getSodiumPoints(mg: Double?): Int = when { mg == null -> 0; mg > 900 -> 10; mg > 810 -> 9; mg > 720 -> 8; mg > 630 -> 7; mg > 540 -> 6; mg > 450 -> 5; mg > 360 -> 4; mg > 270 -> 3; mg > 180 -> 2; mg > 90 -> 1; else -> 0 }
    private fun getFibrePoints(g: Double?): Int = when { g == null -> 0; g > 4.7 -> 5; g > 3.7 -> 4; g > 2.8 -> 3; g > 1.9 -> 2; g > 0.9 -> 1; else -> 0 }
    private fun getProteinPoints(g: Double?): Int = when { g == null -> 0; g > 8.0 -> 5; g > 6.4 -> 4; g > 4.8 -> 3; g > 3.2 -> 2; g > 1.6 -> 1; else -> 0 }

    private fun calculateNutriScoreFromMap(nutrients: Map<String, NutrientData>): Pair<Int, String> {
        val energyKcal = nutrients["Energy"]?.value ?: 0.0
        val energyKJ = energyKcal * 4.184
        val sugarsG = nutrients["Sugars"]?.value ?: 0.0
        val satFatG = nutrients["Saturated Fat"]?.value ?: 0.0
        val sodiumMg = nutrients["Sodium"]?.value ?: 0.0
        val fibreG = nutrients["Fibre"]?.value ?: 0.0
        val proteinG = nutrients["Protein"]?.value ?: 0.0
        
        val negativePoints = getEnergyPointsKJ(energyKJ) + getSugarPoints(sugarsG) + getSaturatedFatPoints(satFatG) + getSodiumPoints(sodiumMg)
        val positivePoints = getFibrePoints(fibreG) + getProteinPoints(proteinG)
        
        val totalScore = negativePoints - positivePoints
        val grade = when { totalScore <= -1 -> "A"; totalScore <= 2 -> "B"; totalScore <= 10 -> "C"; totalScore <= 18 -> "D"; else -> "E" }
        return Pair(totalScore, grade)
    }

    private fun displayNutriScore(grade: String) {
        viewBinding.nutriScoreTextView.text = getString(R.string.nutri_score_display_format, grade)
        val colorRes = when (grade) {
            "A" -> R.color.nutri_score_a
            "B" -> R.color.nutri_score_b
            "C" -> R.color.nutri_score_c
            "D" -> R.color.nutri_score_d
            "E" -> R.color.nutri_score_e
            else -> android.R.color.transparent
        }
        viewBinding.nutriScoreTextView.setBackgroundColor(ContextCompat.getColor(this, colorRes))
        viewBinding.nutriScoreTextView.setTextColor(if (grade == "C" || grade == "D") Color.BLACK else Color.WHITE)
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    companion object {
        private const val TAG = "NutritionInfo"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
    }
}
