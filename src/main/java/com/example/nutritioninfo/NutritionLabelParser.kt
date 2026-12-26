package com.example.nutritioninfo

import android.util.Log
import com.example.nutritioninfo.model.LabelBasis
import com.example.nutritioninfo.model.NutrientSource
import com.example.nutritioninfo.scoring.IngredientsFvlParser
import com.example.nutritioninfo.scoring.PlausibilityScorer
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

data class ParsedLabel(
    val nutrients: Map<String, NutrientData>,
    val isLiquid: Boolean,
    val basis: LabelBasis = if (isLiquid) LabelBasis.PER_100ML else LabelBasis.PER_100G,
    val servingSizeGrams: Double? = null,
    val detectedFruitVegPercent: Double? = null
)

internal data class LabelElement(
    val text: String,
    val left: Int,
    val right: Int,
    val confidence: Float = 1.0f
)

internal data class LabelLine(
    val text: String,
    val left: Int,
    val right: Int,
    val centerY: Int,
    val height: Int,
    val angle: Float = 0f,
    val confidence: Float = 1.0f,
    val elements: List<LabelElement> = emptyList()
) {
    fun distanceTo(x: Int) = maxOf(0, left - x, x - right)

    fun slice(range: IntRange): LabelLine {
        if (text.isEmpty() || range.first < 0 || range.last >= text.length) return this
        val width = right - left
        val newLeft = left + (range.first * width / text.length)
        val newRight = left + ((range.last + 1) * width / text.length)
        return copy(
            text = text.substring(range),
            left = newLeft,
            right = maxOf(newLeft + 1, newRight),
            elements = emptyList()
        )
    }
}

/** Converts ML Kit text from a nutrition label into values per 100 g or 100 ml. */
internal object NutritionLabelParser {
    private val labels = NutrientLabels.DEFAULT
    private val number = Regex("""(?<![.,\d\p{L}])[0-9]+(?:[.,][0-9]+)?(?![.,\d])(?!\s*%)""")
    private val per100 = Regex("""(?<![0-9])(?:per\s*)?100\s*(?:gm?|ml|9)(?![0-9])""")
    private val perServe = Regex("""per\s*(?:serv(?:e|ing)|porti[oó]n|porç|\d+\s*(?:g|ml)?)""")
    private val servingSize = Regex("""(?:serving size|serve|portion|porç|porci[oó]n)[^\d]{0,20}(\d+(?:[.,]\d+)?)\s*(g|ml)\b""")
    private val parenthetical = Regex("""\([^)]*\)""")
    private val zero = Regex("""\bo(?=\s*(?:mg|g)\b)""")
    private val decimalPunct = Regex("""(?<=\d)[.:]+(?=\d)""")
    private val dotLeaders = Regex("""\.{2,}""")
    private val leadingDot = Regex("""(?:^|(?<=\s))\.(?=\d)""")
    private val addedSugars = Regex("""\ba[do]{2}ed\s+sui?[gs]ars\b""")
    private val saturated = Regex("""\bsaturated\s+[ef]a[ti]ty""")
    private val transFatty = Regex("""\btrans\s+fa[ti]ty""")
    private val energyFromFat = Regex("""energy\s*from\s*fat""")
    private val includes = Regex("""\bincludes\s+(\d+(?:[.,]\d+)?)\s*g\s+added sugars?\b""")
    private val orDivider = Regex("""\bor\b""")
    private val ingredientsProse = Regex("""^\s*ingredients\b|\bingredients\s*:""")

    fun parse(result: Text): ParsedLabel {
        if (BuildConfig.DEBUG) {
            Log.d("NutritionInfo", "--- FULL OCR TEXT ---\n${result.text}")
        }
        val lines = result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            val elements = line.elements.mapNotNull { el ->
                val elBox = el.boundingBox ?: return@mapNotNull null
                LabelElement(
                    text = el.text,
                    left = elBox.left,
                    right = elBox.right,
                    confidence = el.confidence ?: line.confidence ?: 1.0f
                )
            }
            LabelLine(
                text = line.text,
                left = box.left,
                right = box.right,
                centerY = box.centerY(),
                height = box.height(),
                angle = line.angle,
                confidence = line.confidence ?: 1.0f,
                elements = elements
            )
        }
        return parseLines(lines, result.text)
    }

    fun parseLines(lines: List<LabelLine>, text: String = lines.joinToString("\n") { it.text }): ParsedLabel {
        val deskewedLines = deskewIfNeeded(lines)
        val header = findColumnHeader(deskewedLines, per100) { line ->
            !line.contains("size") && labels.findIn(line).isEmpty()
        }
        val serving = servingSize.find(text.lowercase())
        val servingGrams = serving?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
        val liquid = header?.text?.contains("ml", ignoreCase = true) ?: (serving?.groupValues?.get(2) == "ml")

        val paragraphNutrients = ParagraphNutritionParser.parse(text, nutrientKeywords)?.toMutableMap()
        val tableResult = parseTable(deskewedLines, header, servingGrams)
        val tableNutrients = tableResult.nutrients

        val chosenNutrients: MutableMap<String, NutrientData>
        val chosenBasis: LabelBasis
        val chosenServing: Double?

        val detectedFvl = IngredientsFvlParser.extractFruitVegPercent(text)

        if (paragraphNutrients != null && tableNutrients.isNotEmpty()) {
            val paraLabel = buildLabelWithDerivedSodium(
                paragraphNutrients,
                liquid,
                if (liquid) LabelBasis.PER_100ML else LabelBasis.PER_100G,
                null,
                detectedFvl
            )
            val tableLabel = buildLabelWithDerivedSodium(
                tableNutrients,
                liquid,
                tableResult.basis,
                tableResult.servingSize,
                detectedFvl
            )
            return PlausibilityScorer.chooseBetter(tableLabel, paraLabel)
        } else if (paragraphNutrients != null) {
            chosenNutrients = paragraphNutrients
            chosenBasis = if (liquid) LabelBasis.PER_100ML else LabelBasis.PER_100G
            chosenServing = null
        } else {
            chosenNutrients = tableNutrients
            chosenBasis = tableResult.basis
            chosenServing = tableResult.servingSize
        }

        return buildLabelWithDerivedSodium(chosenNutrients, liquid, chosenBasis, chosenServing, detectedFvl)
    }

    private fun buildLabelWithDerivedSodium(
        nutrients: MutableMap<String, NutrientData>,
        isLiquid: Boolean,
        basis: LabelBasis,
        servingSizeGrams: Double?,
        detectedFruitVegPercent: Double?
    ): ParsedLabel {
        nutrients["Salt"]?.let { salt ->
            nutrients.putIfAbsent(
                "Sodium",
                NutrientData("Sodium", salt.value * 400.0, "mg", salt.source, salt.confidence)
            )
        }
        return ParsedLabel(nutrients, isLiquid, basis, servingSizeGrams, detectedFruitVegPercent)
    }

    /**
     * Rotates line coordinates by the median ML Kit line angle when the label is skewed
     * (between 1.5° and 25°), so horizontal rows align cleanly before grouping.
     */
    private fun deskewIfNeeded(lines: List<LabelLine>): List<LabelLine> {
        if (lines.size < 3) return lines
        val angles = lines.map { it.angle }.filter { it.isFinite() && abs(it) <= 25f }.sorted()
        if (angles.isEmpty()) return lines
        val medianAngle = angles[angles.size / 2]
        if (abs(medianAngle) < 1.5f) return lines

        val rad = Math.toRadians(-medianAngle.toDouble())
        val cosA = cos(rad)
        val sinA = sin(rad)
        val cx = lines.map { (it.left + it.right) / 2.0 }.average()
        val cy = lines.map { it.centerY.toDouble() }.average()

        return lines.map { line ->
            val halfW = (line.right - line.left) / 2.0
            val dx = (line.left + line.right) / 2.0 - cx
            val dy = line.centerY - cy
            val rotX = cx + dx * cosA - dy * sinA
            val rotY = cy + dx * sinA + dy * cosA
            val shiftX = (rotX - (line.left + line.right) / 2.0).toInt()
            line.copy(
                left = (rotX - halfW).toInt(),
                right = (rotX + halfW).toInt(),
                centerY = rotY.toInt(),
                elements = line.elements.map { el ->
                    el.copy(left = el.left + shiftX, right = el.right + shiftX)
                }
            )
        }
    }

    private fun findColumnHeader(
        lines: List<LabelLine>,
        pattern: Regex,
        excludeMatch: Regex? = null,
        predicate: (String) -> Boolean
    ): LabelLine? {
        for (item in lines) {
            val lower = item.text.lowercase()
            if (!predicate(lower)) continue
            val excluded = excludeMatch?.findAll(lower)?.map { it.range }?.toList().orEmpty()
            val match = pattern.findAll(lower).firstOrNull { cand ->
                excluded.none { ex -> cand.range.first <= ex.last && ex.first <= cand.range.last }
            } ?: continue
            // Only slice the bounding box when OCR merged adjacent columns into one line
            // (e.g. "Nutrition Information |Per 1009Per Servel"), preserving full width for
            // standalone headers like "PER 30 - 200ml".
            val mergedColumns = lower.contains('|') ||
                (per100.containsMatchIn(lower) && perServe.findAll(lower).any { s ->
                    per100.findAll(lower).none { p -> s.range.first <= p.range.last && p.range.first <= s.range.last }
                })
            return if (mergedColumns && (match.range.first > 0 || match.range.last < lower.length - 1)) {
                item.slice(match.range)
            } else {
                item
            }
        }
        return null
    }

    private fun normalize(text: String) = text.lowercase()
        .replace('ğ', 'g')
        .replace(dotLeaders, " ")
        .replace(decimalPunct, ".")
        .replace(leadingDot, " ")
        .replace(zero, "0")
        .replace("s0dium", "sodium")
        .replace(saturated, "saturated fat ")
        .replace(transFatty, "trans fat ")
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

    private data class Reading(val digits: String, val x: Int, val suffix: String, val confidence: Float = 1.0f)

    private data class AnalyzedRow(
        val index: Int,
        val lines: List<LabelLine>,
        val source: String,
        val names: List<NutrientLabel>,
        val values: Map<Int, Reading>,
        val centerY: Int,
        val height: Int
    )

    private data class TableParseResult(
        val nutrients: MutableMap<String, NutrientData>,
        val basis: LabelBasis,
        val servingSize: Double?
    )

    private fun readingsIn(row: List<LabelLine>): Map<Int, Reading> {
        val values = mutableMapOf<Int, Reading>()
        var offset = 0
        for (line in row) {
            for (match in number.findAll(line.text)) {
                val digits = match.value.replace(',', '.')
                if (!digits.toDouble().isFinite()) continue
                val matchedElement = findMatchingElement(line, match.value)
                val x = if (matchedElement != null) {
                    (matchedElement.left + matchedElement.right) / 2
                } else {
                    val center = match.range.first + digits.length / 2.0
                    line.left + (center * (line.right - line.left) / line.text.length).toInt()
                }
                val confidence = matchedElement?.confidence ?: line.confidence
                val suffix = line.text.substring(match.range.last + 1).trimStart()
                values[offset + match.range.first] = Reading(digits, x, suffix, confidence)
            }
            offset += line.text.length + 1
        }
        return values
    }

    private fun findMatchingElement(line: LabelLine, rawToken: String): LabelElement? {
        if (line.elements.isEmpty()) return null
        val normalizedToken = rawToken.replace(',', '.')
        val matches = line.elements.filter { el ->
            val normEl = normalize(el.text)
            normEl.contains(normalizedToken) || normEl.contains(rawToken)
        }
        return matches.singleOrNull()
    }

    private fun parseTable(lines: List<LabelLine>, header: LabelLine?, size: Double?): TableParseResult {
        val serve = findColumnHeader(lines, perServe, excludeMatch = per100) { line ->
            !line.contains("rda") && !line.contains('%') && !line.contains("size")
        }

        val grouped = rows(lines.map { it.copy(text = normalize(it.text)) })
        val analyzed = grouped.mapIndexed { idx, row ->
            val source = row.joinToString(" ") { it.text }
            val isIngredientsLine = ingredientsProse.containsMatchIn(source)
            val names = if (energyFromFat.containsMatchIn(source) || isIngredientsLine) {
                emptyList()
            } else {
                labels.findIn(source).ifEmpty {
                    if (source.startsWith("kcal ")) listOf(NutrientLabel("Energy", 0, 4)) else emptyList()
                }
            }
            val values = readingsIn(row)
            val avgY = row.map { it.centerY }.average().toInt()
            val maxH = row.maxOf { it.height }
            AnalyzedRow(idx, row, source, names, values, avgY, maxH)
        }

        val readings = linkedMapOf<String, Reading>()
        val unmatchedNameRows = mutableListOf<Pair<AnalyzedRow, NutrientLabel>>()
        val headerY = header?.centerY ?: Int.MIN_VALUE

        // Identify the primary nutrition-table ROI from rows that have a nutrient label
        // AND a column-aligned numeric reading below the header. Process ROI rows first so
        // marketing callouts ("0g trans fat", "low salt") or side prose cannot steal slots.
        val anchorRows = analyzed.filter { row ->
            row.centerY > headerY &&
                row.names.isNotEmpty() &&
                row.names.any { !it.isAmbiguous } &&
                row.values.isNotEmpty() &&
                pickColumnReading(row.values.values, header, serve) != null
        }
        val roiTopY = if (anchorRows.size >= 2) {
            anchorRows.minOf { it.centerY } - anchorRows.maxOf { it.height }
        } else {
            Int.MIN_VALUE
        }
        val roiBottomY = if (anchorRows.size >= 2) {
            anchorRows.maxOf { it.centerY } + anchorRows.maxOf { it.height }
        } else {
            Int.MAX_VALUE
        }

        val prioritizedRows = analyzed.sortedWith(
            compareBy<AnalyzedRow>(
                { !(it.centerY in roiTopY..roiBottomY) },
                { it.centerY <= headerY },
                { it.index }
            )
        )

        for (row in prioritizedRows) {
            if (row.names.isEmpty()) continue
            val included = includes.find(row.source)?.groups?.get(1)?.range?.first
            row.names.forEachIndexed { index, name ->
                if (name.name in readings) return@forEachIndexed
                // Avoid letting an ambiguous keyword ("trans", "carbo", "sal") outside the table ROI
                // populate a nutrient slot from stray marketing/prose lines.
                if (name.isAmbiguous && anchorRows.size >= 2 && row.centerY !in roiTopY..roiBottomY) {
                    return@forEachIndexed
                }
                val end = row.names.getOrNull(index + 1)?.start ?: row.source.length
                val candidates = row.values.filterKeys {
                    if (name.name == "Added Sugars" && included != null) it == included else it in name.end until end
                }.values
                val value = pickColumnReading(candidates, header, serve)
                if (value == null) {
                    if (row.names.size == 1 && row.centerY > headerY) {
                        unmatchedNameRows += row to name
                    }
                    return@forEachIndexed
                }
                readings[name.name] = if (name.name == "Energy" && row.source.contains("kj")) {
                    value.copy(suffix = "kj")
                } else value
            }
        }

        // Second pass: rescue values separated from their nutrient name by slight image skew
        // or multi-line merged cells (e.g. "14.9 g / OR / 7.6 g"), using ONLY value-only rows
        // that have no nutrient names of their own and sit between adjacent nutrient rows.
        if (unmatchedNameRows.isNotEmpty() && header != null) {
            val nutrientRowIndices = analyzed.filter { it.names.isNotEmpty() }.map { it.index }
            val claimedValueRows = mutableSetOf<Int>()
            for ((row, name) in unmatchedNameRows) {
                if (name.name in readings) continue
                val prevNutrientIdx = nutrientRowIndices.lastOrNull { it < row.index } ?: -1
                val nextNutrientIdx = nutrientRowIndices.firstOrNull { it > row.index } ?: analyzed.size
                val maxVerticalGap = (row.height * 1.8).toInt().coerceAtLeast(18)

                val hasOrDivider = orDivider.containsMatchIn(row.source)
                val candidateRows = analyzed.filter { cand ->
                    cand.index > prevNutrientIdx &&
                        cand.index < nextNutrientIdx &&
                        cand.index != row.index &&
                        cand.names.isEmpty() &&
                        cand.values.isNotEmpty() &&
                        cand.centerY > headerY &&
                        cand.index !in claimedValueRows &&
                        abs(cand.centerY - row.centerY) <= maxVerticalGap &&
                        !energyFromFat.containsMatchIn(cand.source) &&
                        !per100.containsMatchIn(cand.source) &&
                        !perServe.containsMatchIn(cand.source) &&
                        !cand.source.contains("serving") &&
                        !cand.source.contains("serve") &&
                        !cand.source.contains("rda") &&
                        !cand.source.contains("approximate") &&
                        !cand.source.contains("cholesterol")
                }.sortedWith(
                    if (hasOrDivider) {
                        // For dual-option cells like "14.9 g / OR / 7.6 g", select the first (upper) value.
                        compareBy<AnalyzedRow> { it.centerY }
                    } else {
                        compareBy<AnalyzedRow> { abs(it.centerY - row.centerY) }.thenBy { it.centerY }
                    }
                )

                for (candRow in candidateRows) {
                    val value = pickColumnReading(candRow.values.values, header, serve) ?: continue
                    readings[name.name] = if (name.name == "Energy" && row.source.contains("kj")) {
                        value.copy(suffix = "kj")
                    } else value
                    claimedValueRows += candRow.index
                    break
                }
            }
        }

        val scaledFromServing = header == null && serve != null && size != null && size > 0
        val scale = if (scaledFromServing) 100.0 / size else 1.0
        val liquid = header?.text?.contains("ml", ignoreCase = true) == true
        val basis = when {
            scaledFromServing -> LabelBasis.PER_SERVING_SCALED
            liquid -> LabelBasis.PER_100ML
            else -> LabelBasis.PER_100G
        }
        return TableParseResult(
            nutrients = convert(readings, scale),
            basis = basis,
            servingSize = if (scaledFromServing) size else null
        )
    }

    private fun pickColumnReading(
        candidates: Collection<Reading>,
        header: LabelLine?,
        serve: LabelLine?
    ): Reading? {
        val value = candidates.minByOrNull { header?.distanceTo(it.x) ?: 0 } ?: return null
        if (header != null && serve != null && serve.distanceTo(value.x) == 0 &&
            header.distanceTo(value.x) > 0
        ) {
            return null
        }
        return value
    }

    private fun convert(readings: Map<String, Reading>, scale: Double): MutableMap<String, NutrientData> {
        val grams = readings.filterKeys { it != "Energy" && it != "Sodium" }
        // A repeated unlabelled .09 / 09 suffix in a damaged column is often ".0g".
        val suspect = grams.values.filter { it.digits.endsWith("09") && !it.suffix.startsWith("g") }
        val mergedUnits = suspect.any { '.' !in it.digits && it.digits.toDouble() > 100 } &&
            suspect.any { it.digits.endsWith(".09") }
        // If other gram values in this table carry an explicit "g" suffix with <=1 decimal place,
        // an unlabelled "\d+\.\d9" reading (e.g. "0.19" for "0.1g", "5.49" for "5.4g") is a misread "g".
        val explicitGrams = grams.values.filter { it.suffix.startsWith("g") }
        val oneDecimalGramColumn = explicitGrams.size >= 2 && explicitGrams.none {
            val dot = it.digits.indexOf('.')
            dot >= 0 && it.digits.length - dot - 1 >= 2
        }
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
                    val dotIdx = digits.indexOf('.')
                    if (!reading.suffix.startsWith("g") && digits == "09") {
                        // Standalone "09" without a gram suffix is OCR misreading "0g".
                        value = 0.0
                    } else if (digits.length == 2 && digits.startsWith('0') && dotIdx < 0) {
                        // Leading zero on a 2-digit gram value (e.g. "06g", "02g") indicates a lost decimal point.
                        value /= 10.0
                    } else if (oneDecimalGramColumn && !reading.suffix.startsWith("g") &&
                        dotIdx >= 0 && digits.length - dotIdx - 1 == 2 && digits.endsWith('9')
                    ) {
                        value = digits.dropLast(1).toDouble()
                    } else if (!reading.suffix.startsWith("g") && digits.endsWith('9') && digits.length > 1) {
                        if (mergedUnits && digits.endsWith("09")) {
                            value = digits.dropLast(1).toDouble()
                            if (dotIdx < 0) value /= 10
                        } else if (value > 100 && dotIdx < 0) {
                            value = digits.dropLast(1).toDouble()
                        }
                    }
                    while (value > 100) value /= 10
                    "g"
                }
            }
            nutrients[name] = NutrientData(
                name = name,
                value = value * scale,
                unit = unit,
                source = NutrientSource.OCR_TABLE,
                confidence = reading.confidence
            )
        }
        val fat = nutrients["Fat"]?.value
        val saturated = nutrients["Saturated Fat"]
        if (mergedUnits && fat != null && saturated != null && saturated.value > fat && saturated.value / 10 <= fat) {
            nutrients["Saturated Fat"] = saturated.copy(value = saturated.value / 10)
        }
        val sugars = nutrients["Sugars"]?.value
        val addedSugarsReading = readings["Added Sugars"]
        val addedSugarsVal = nutrients["Added Sugars"]
        if (sugars != null && addedSugarsVal != null && addedSugarsReading != null &&
            '.' !in addedSugarsReading.digits && addedSugarsVal.value > sugars && addedSugarsVal.value / 10 <= sugars
        ) {
            nutrients["Added Sugars"] = addedSugarsVal.copy(value = addedSugarsVal.value / 10)
        }
        return nutrients
    }
}
