package com.example.nutritioninfo.data

import com.example.nutritioninfo.NutrientData
import com.example.nutritioninfo.ParsedLabel
import com.example.nutritioninfo.model.LabelBasis
import com.example.nutritioninfo.model.NutrientSource
import com.example.nutritioninfo.scoring.ScoreResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class ScanHistoryEntry(
    val id: Long,
    val timestampMs: Long,
    val title: String,
    val label: ParsedLabel,
    val gradeLetter: String?,
    val score: Int?
)

/**
 * Lightweight local JSON persistence for recent scans and user accuracy feedback.
 */
internal class ScanHistoryStore(private val storageDir: File) {
    private val historyFile = File(storageDir, "scan_history.json")
    private val feedbackFile = File(storageDir, "feedback_log.jsonl")

    suspend fun loadHistory(): List<ScanHistoryEntry> = withContext(Dispatchers.IO) {
        if (!historyFile.exists()) return@withContext emptyList()
        runCatching {
            val array = JSONArray(historyFile.readText())
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val nutrientsObj = obj.getJSONObject("nutrients")
                    val nutrients = linkedMapOf<String, NutrientData>()
                    for (key in nutrientsObj.keys()) {
                        val nObj = nutrientsObj.getJSONObject(key)
                        val source = runCatching {
                            NutrientSource.valueOf(nObj.optString("source", NutrientSource.OCR_TABLE.name))
                        }.getOrDefault(NutrientSource.OCR_TABLE)
                        nutrients[key] = NutrientData(
                            name = key,
                            value = nObj.getDouble("value"),
                            unit = nObj.getString("unit"),
                            source = source,
                            confidence = nObj.optDouble("confidence", 1.0).toFloat()
                        )
                    }
                    val isLiquid = obj.optBoolean("isLiquid", false)
                    val basis = runCatching {
                        LabelBasis.valueOf(obj.optString("basis", if (isLiquid) LabelBasis.PER_100ML.name else LabelBasis.PER_100G.name))
                    }.getOrDefault(if (isLiquid) LabelBasis.PER_100ML else LabelBasis.PER_100G)
                    val serving = if (obj.has("servingSizeGrams") && !obj.isNull("servingSizeGrams")) {
                        obj.getDouble("servingSizeGrams")
                    } else {
                        null
                    }
                    add(
                        ScanHistoryEntry(
                            id = obj.getLong("id"),
                            timestampMs = obj.getLong("timestampMs"),
                            title = obj.optString("title", "Scanned label"),
                            label = ParsedLabel(nutrients, isLiquid, basis, serving),
                            gradeLetter = obj.optString("gradeLetter").takeIf { it.isNotEmpty() },
                            score = if (obj.has("score") && !obj.isNull("score")) obj.getInt("score") else null
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun saveEntry(
        title: String,
        label: ParsedLabel,
        scoreResult: ScoreResult
    ): List<ScanHistoryEntry> = withContext(Dispatchers.IO) {
        if (label.nutrients.isEmpty()) return@withContext loadHistory()
        val now = System.currentTimeMillis()
        val computed = scoreResult as? ScoreResult.Computed
        val entry = ScanHistoryEntry(
            id = now,
            timestampMs = now,
            title = title,
            label = label,
            gradeLetter = computed?.grade?.letter,
            score = computed?.score
        )
        val updated = (listOf(entry) + loadHistory()).take(MAX_ENTRIES)
        writeHistory(updated)
        updated
    }

    suspend fun clearHistory(): List<ScanHistoryEntry> = withContext(Dispatchers.IO) {
        runCatching { historyFile.delete() }
        emptyList()
    }

    suspend fun recordFeedback(
        sourceLabel: String,
        isPositive: Boolean,
        label: ParsedLabel
    ) = withContext(Dispatchers.IO) {
        runCatching {
            storageDir.mkdirs()
            val record = JSONObject().apply {
                put("timestampMs", System.currentTimeMillis())
                put("source", sourceLabel)
                put("positive", isPositive)
                put("isLiquid", label.isLiquid)
                put("nutrients", JSONObject().apply {
                    label.nutrients.forEach { (k, v) -> put(k, v.value) }
                })
            }
            feedbackFile.appendText(record.toString() + "\n")
        }
    }

    private fun writeHistory(entries: List<ScanHistoryEntry>) {
        runCatching {
            storageDir.mkdirs()
            val array = JSONArray()
            for (entry in entries) {
                val obj = JSONObject().apply {
                    put("id", entry.id)
                    put("timestampMs", entry.timestampMs)
                    put("title", entry.title)
                    put("isLiquid", entry.label.isLiquid)
                    put("basis", entry.label.basis.name)
                    if (entry.label.servingSizeGrams != null) {
                        put("servingSizeGrams", entry.label.servingSizeGrams)
                    }
                    if (entry.gradeLetter != null) put("gradeLetter", entry.gradeLetter)
                    if (entry.score != null) put("score", entry.score)
                    put("nutrients", JSONObject().apply {
                        entry.label.nutrients.forEach { (k, v) ->
                            put(k, JSONObject().apply {
                                put("value", v.value)
                                put("unit", v.unit)
                                put("source", v.source.name)
                                put("confidence", v.confidence.toDouble())
                            })
                        }
                    })
                }
                array.put(obj)
            }
            historyFile.writeText(array.toString())
        }
    }

    companion object {
        private const val MAX_ENTRIES = 30
    }
}
