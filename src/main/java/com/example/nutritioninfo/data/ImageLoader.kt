package com.example.nutritioninfo.data

import android.content.ContentResolver
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.camera.core.ImageProxy
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal data class LoadedImage(
    val bitmap: Bitmap?,
    val rotationDegrees: Int,
    val sourceLabel: String?
)

/**
 * Decodes bitmaps off the main thread on [Dispatchers.IO] with downsampling so large 12 MP+
 * scanner/camera images never block the UI thread or trigger OOMs.
 */
internal object ImageLoader {
    const val DEFAULT_OCR_MAX_EDGE = 2400

    suspend fun listSampleAssets(assets: AssetManager): List<String> = withContext(Dispatchers.IO) {
        val dirs = listOf("", "tune", "holdout")
        buildList {
            for (dir in dirs) {
                try {
                    val entries = assets.list(dir).orEmpty()
                    for (entry in entries) {
                        val lower = entry.lowercase(Locale.ROOT)
                        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")) {
                            add(if (dir.isEmpty()) entry else "$dir/$entry")
                        }
                    }
                } catch (_: IOException) {
                    // Ignore missing optional directories.
                }
            }
        }.sorted()
    }

    suspend fun decodeUri(
        resolver: ContentResolver,
        uri: Uri,
        maxEdge: Int = DEFAULT_OCR_MAX_EDGE,
        sourceLabel: String? = null
    ): LoadedImage = withContext(Dispatchers.IO) {
        val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(resolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > maxEdge) {
                    val scale = maxEdge.toFloat() / longest
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1)
                    )
                }
                // ML Kit requires a CPU-readable software bitmap.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            decodeSampledFromUri(resolver, uri, maxEdge)
                ?: throw IOException("Unable to decode image URI: $uri")
        }
        LoadedImage(bitmap = bitmap, rotationDegrees = 0, sourceLabel = sourceLabel)
    }

    suspend fun decodeAsset(
        assets: AssetManager,
        fileName: String,
        maxEdge: Int = DEFAULT_OCR_MAX_EDGE
    ): LoadedImage = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        assets.open(fileName).use { BitmapFactory.decodeStream(it, null, bounds) }

        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = assets.open(fileName).use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Unable to decode asset: $fileName")
        LoadedImage(bitmap = bitmap, rotationDegrees = 0, sourceLabel = fileName)
    }

    suspend fun decodeImageProxy(
        imageProxy: ImageProxy,
        maxEdge: Int = DEFAULT_OCR_MAX_EDGE
    ): LoadedImage = withContext(Dispatchers.IO) {
        val rotation = imageProxy.imageInfo.rotationDegrees
        val rawBitmap = try {
            imageProxy.toBitmap()
        } finally {
            imageProxy.close()
        }
        val upright = if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            if (rotated !== rawBitmap) rawBitmap.recycle()
            rotated
        } else {
            rawBitmap
        }
        val longest = maxOf(upright.width, upright.height)
        val finalBitmap = if (longest > maxEdge) {
            val scale = maxEdge.toFloat() / longest
            val scaled = upright.scale(
                (upright.width * scale).toInt().coerceAtLeast(1),
                (upright.height * scale).toInt().coerceAtLeast(1)
            )
            if (scaled !== upright) upright.recycle()
            scaled
        } else {
            upright
        }
        LoadedImage(bitmap = finalBitmap, rotationDegrees = 0, sourceLabel = null)
    }

    private fun decodeSampledFromUri(
        resolver: ContentResolver,
        uri: Uri,
        maxEdge: Int
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    internal fun calculateInSampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var inSampleSize = 1
        val longest = maxOf(width, height)
        if (longest > maxEdge) {
            while (longest / (inSampleSize * 2) >= maxEdge) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
}
