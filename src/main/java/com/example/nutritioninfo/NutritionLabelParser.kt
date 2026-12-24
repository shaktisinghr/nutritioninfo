package com.example.nutritioninfo

import android.util.Log
import com.google.mlkit.vision.text.Text

internal data class ParsedLabel(val nutrients: Map<String, NutrientData>, val isLiquid: Boolean)
internal data class LabelLine(val text: String, val left: Int, val right: Int, val centerY: Int, val height: Int) {
    fun distanceTo(x: Int) = maxOf(0, left - x, x - right)
}

/** Converts ML Kit text from a nutrition label into values per 100 g or 100 ml. */
internal object NutritionLabelParser {
    private val labels = NutrientLabels(nutrientKeywords)
    private val number = Regex("""(?<![.,\d\p{L}])[0-9]+(?:[.,][0-9]+)?(?![.,\d])(?!\s*%)""")
    private val per100 = Regex("""\b(?:per\s*)?100\s*(?:gm?|ml|9)\b""")
    private val perServe = Regex("""\bper\s*(?:serv(?:e|ing)|porti[oó]n|porç|\d+\s*(?:g|ml)?)\b""")
    private val servingSize = Regex("""(?:serving size|serve|portion|porç|porci[oó]n)[^\d]{0,20}(\d+(?:[.,]\d+)?)\s*(g|ml)\b""")
    private val parenthetical = Regex("""\([^)]*\)""")
    private val zero = Regex("""\bo(?=\s*(?:mg|g)\b)""")
    private val decimal = Regex("""(?<=\d):(?=\d)""")
    private val addedSugars = Regex("""\ba[do]{2}ed\s+sui?[gs]ars\b""")
    private val saturated = Regex("""\bsaturated\s+[ef]a[ti]ty\b""")
    private val includes = Regex("""\bincludes\s+(\d+(?:[.,]\d+)?)\s*g\s+added sugars?\b""")

    fun parse(result: Text): ParsedLabel {
        Log.d("NutritionInfo", "--- FULL OCR TEXT ---\n${result.text}")
        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            LabelLine(line.text, box.left, box.right, box.centerY(), box.height())
        }
        return parseLines(lines, result.text)
    }

    fun parseLines(lines: List<LabelLine>, text: String = lines.joinToString("\n") { it.text }): ParsedLabel {
        val header = lines.firstOrNull {
            val line = it.text.lowercase()
            per100.containsMatchIn(line) && !line.contains("size") && labels.findIn(line).isEmpty()
        }
        val serving = servingSize.find(text.lowercase())
        val liquid = header?.text?.contains("ml", ignoreCase = true) ?: (serving?.groupValues?.get(2) == "ml")
        val nutrients = ParagraphNutritionParser.parse(text, nutrientKeywords)?.toMutableMap()
            ?: parseTable(lines, header, serving?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull())

        nutrients["Salt"]?.let { salt ->
            nutrients.putIfAbsent("Sodium", NutrientData("Sodium", salt.value * 400.0, "mg"))
        }
        return ParsedLabel(nutrients, liquid)
    }

    private fun normalize(text: String) = text.lowercase()
        .replace('ğ', 'g').replace(decimal, ".").replace(zero, "0")
        .replace("s0dium", "sodium").replace(saturated, "saturated fat")
        .replace(addedSugars, "added sugars")
        .replace(parenthetical, " ")

    // A fixed pixel grid splits aligned cells at bin boundaries and merges short adjacent rows.
    private fun rows(lines: List<LabelLine>): List<List<LabelLine>> {
        val rows = mutableListOf<MutableList<LabelLine>>()
        for (line in lines.sortedBy { it.centerY }) {
            val anchor = rows.lastOrNull()?.first()
            if (anchor == null || (line.centerY - anchor.centerY) * 3 > minOf(line.height, anchor.height)) {
                rows.add(mutableListOf(line))
            } else {
                rows.last().add(line)
            }
        }
        return rows.map { it.sortedBy(LabelLine::left) }
    }

    private data class Reading(val digits: String, val x: Int, val suffix: String)

    private fun readingsIn(row: List<LabelLine>): Map<Int, Reading> {
        val values = mutableMapOf<Int, Reading>()
        var offset = 0
        for (line in row) {
            for (match in number.findAll(line.text)) {
                val digits = match.value.replace(',', '.')
                if (!digits.toDouble().isFinite()) continue
                val center = match.range.first + digits.length / 2.0
                val x = line.left + (center * (line.right - line.left) / line.text.length).toInt()
                val suffix = line.text.substring(match.range.last + 1).trimStart()
                values[offset + match.range.first] = Reading(digits, x, suffix)
            }
            offset += line.text.length + 1
        }
        return values
    }

    private fun parseTable(lines: List<LabelLine>, header: LabelLine?, size: Double?): MutableMap<String, NutrientData> {
        val serve = lines.firstOrNull {
            val line = it.text.lowercase()
            perServe.containsMatchIn(line) && !line.contains("rda") && !line.contains('%') && it != header
        }
        val readings = linkedMapOf<String, Reading>()
        for (row in rows(lines.map { it.copy(text = normalize(it.text)) })) {
            val source = row.joinToString(" ") { it.text }
            if (source.contains("energy from fat")) continue
            val names = labels.findIn(source).ifEmpty {
                if (source.startsWith("kcal ")) listOf(NutrientLabel("Energy", 0, 4)) else emptyList()
            }
            if (names.isEmpty()) continue
            val values = readingsIn(row)
            val included = includes.find(source)?.groups?.get(1)?.range?.first
            names.forEachIndexed { index, name ->
                if (name.name in readings) return@forEachIndexed
                val end = names.getOrNull(index + 1)?.start ?: source.length
                val candidates = values.filterKeys {
                    if (name.name == "Added Sugars" && included != null) it == included else it in name.end until end
                }.values
                val value = candidates.minByOrNull { header?.distanceTo(it.x) ?: 0 } ?: return@forEachIndexed
                if (header != null && serve != null && serve.distanceTo(value.x) == 0 &&
                    header.distanceTo(value.x) > 0) return@forEachIndexed
                readings[name.name] = if (name.name == "Energy" && source.contains("kj")) {
                    value.copy(suffix = "kj")
                } else value
            }
        }

        val scale = if (header == null && serve != null && size != null && size > 0) 100 / size else 1.0
        return convert(readings, scale)
    }

    private fun convert(readings: Map<String, Reading>, scale: Double): MutableMap<String, NutrientData> {
        val grams = readings.filterKeys { it != "Energy" && it != "Sodium" }
        // A repeated unlabelled .09 / 09 suffix in a damaged column is often ".0g".
        val suspect = grams.values.filter { it.digits.endsWith("09") && !it.suffix.startsWith("g") }
        val mergedUnits = suspect.any { '.' !in it.digits && it.digits.toDouble() > 100 } &&
            suspect.any { it.digits.endsWith(".09") }
        val nutrients = mutableMapOf<String, NutrientData>()
        for ((name, reading) in readings) {
            val digits = reading.digits
            var value = digits.toDouble()
            val unit = when (name) {
                "Energy" -> {
                    if (reading.suffix.startsWith("kj") || (value > 1000 && !reading.suffix.startsWith("kcal"))) value /= 4.184
                    "kcal"
                }
                "Sodium" -> {
                    while (value > 50000) value /= 10
                    "mg"
                }
                else -> {
                    if (!reading.suffix.startsWith("g") && digits.endsWith('9') && digits.length > 1) {
                        if (mergedUnits && digits.endsWith("09")) {
                            value = digits.dropLast(1).toDouble()
                            if ('.' !in digits) value /= 10
                        } else if (value > 100 && '.' !in digits) {
                            value = digits.dropLast(1).toDouble()
                        }
                    }
                    while (value > 100) value /= 10
                    "g"
                }
            }
            nutrients[name] = NutrientData(name, value * scale, unit)
        }
        val fat = nutrients["Fat"]?.value
        val saturated = nutrients["Saturated Fat"]
        if (mergedUnits && fat != null && saturated != null && saturated.value > fat && saturated.value / 10 <= fat) {
            nutrients["Saturated Fat"] = saturated.copy(value = saturated.value / 10)
        }
        return nutrients
    }
}
