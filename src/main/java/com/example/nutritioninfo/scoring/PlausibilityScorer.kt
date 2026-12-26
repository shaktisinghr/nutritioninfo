package com.example.nutritioninfo.scoring

import com.example.nutritioninfo.ParsedLabel
import kotlin.math.abs

data class PlausibilityReport(
    val score: Double,
    val hierarchyViolations: Int,
    val massBalanceViolation: Boolean,
    val energyMismatch: Boolean,
    val saltSodiumMismatch: Boolean,
    val rangeViolations: Int,
    val missingScoreInputs: Int
) {
    val totalViolations: Int
        get() = hierarchyViolations +
            (if (massBalanceViolation) 1 else 0) +
            (if (energyMismatch) 1 else 0) +
            (if (saltSodiumMismatch) 1 else 0) +
            rangeViolations

    val isLowPlausibility: Boolean
        get() = totalViolations > 0 || missingScoreInputs > 0
}

/**
 * Scores a candidate [ParsedLabel] against nutritional physics & consistency constraints:
 * - Hierarchy: sat <= fat, sugars <= carbs, added <= sugars, fibre <= carbs
 * - Mass balance: fat + carbs + protein + salt <= ~102 g / 100 g
 * - Atwater energy: E_kcal ~= 9*F + 4*C + 4*P (+ 2*fibre for EU labels)
 * - Salt <-> Sodium consistency: salt ~= sodium * 2.5 / 1000
 * - Plausible nutrient ranges and mean OCR confidence
 */
object PlausibilityScorer {

    private const val HIERARCHY_EPS = 0.15
    private const val MASS_BALANCE_MAX_G = 104.0

    fun evaluate(parsed: ParsedLabel): PlausibilityReport {
        val n = parsed.nutrients
        if (n.isEmpty()) {
            return PlausibilityReport(
                score = -100.0,
                hierarchyViolations = 0,
                massBalanceViolation = false,
                energyMismatch = false,
                saltSodiumMismatch = false,
                rangeViolations = 0,
                missingScoreInputs = 4
            )
        }

        val energy = n["Energy"]?.value
        val fat = n["Fat"]?.value
        val sat = n["Saturated Fat"]?.value
        val trans = n["Trans Fat"]?.value
        val carb = n["Carbohydrate"]?.value
        val sugars = n["Sugars"]?.value
        val added = n["Added Sugars"]?.value
        val protein = n["Protein"]?.value
        val fibre = n["Fibre"]?.value
        val salt = n["Salt"]?.value
        val sodium = n["Sodium"]?.value

        var score = 0.0
        var hierarchyViolations = 0

        // Coverage reward
        score += n.size * 2.0

        // Hierarchy constraints
        if (fat != null && sat != null) {
            if (sat <= fat + HIERARCHY_EPS) score += 2.0 else { hierarchyViolations++; score -= 8.0 }
        }
        if (fat != null && trans != null) {
            if (trans <= fat + HIERARCHY_EPS) score += 1.0 else { hierarchyViolations++; score -= 6.0 }
        }
        if (carb != null && sugars != null) {
            if (sugars <= carb + HIERARCHY_EPS) score += 2.0 else { hierarchyViolations++; score -= 8.0 }
        }
        if (sugars != null && added != null) {
            if (added <= sugars + HIERARCHY_EPS) score += 2.0 else { hierarchyViolations++; score -= 8.0 }
        }
        if (carb != null && fibre != null) {
            if (fibre <= carb + HIERARCHY_EPS) score += 1.0 else { hierarchyViolations++; score -= 4.0 }
        }

        // Mass balance: fat + carbs + protein + salt <= ~104g (fibre may already be inside carbs)
        val saltEquiv = salt ?: (sodium?.let { it * 2.5 / 1000.0 } ?: 0.0)
        val macroSum = (fat ?: 0.0) + (carb ?: 0.0) + (protein ?: 0.0) + saltEquiv
        val massBalanceViolation = macroSum > MASS_BALANCE_MAX_G
        if (massBalanceViolation) {
            score -= 10.0
        } else if (fat != null && carb != null && protein != null) {
            score += 2.0
        }

        // Atwater energy check when all three primary macros and energy are present
        var energyMismatch = false
        if (energy != null && fat != null && carb != null && protein != null) {
            val baseAtwater = 9.0 * fat + 4.0 * carb + 4.0 * protein
            val withFibre = baseAtwater + 2.0 * (fibre ?: 0.0)
            // US labels include fibre in carbs (net carb = carb - fibre, fibre = 2 kcal/g)
            val usAdjusted = if (fibre != null && carb >= fibre) {
                9.0 * fat + 4.0 * (carb - fibre) + 2.0 * fibre + 4.0 * protein
            } else {
                baseAtwater
            }
            val closestDiff = minOf(
                abs(energy - baseAtwater),
                abs(energy - withFibre),
                abs(energy - usAdjusted)
            )
            val tolerance = maxOf(45.0, energy * 0.22)
            if (closestDiff <= tolerance) {
                score += 4.0
            } else {
                energyMismatch = true
                score -= 6.0
            }
        }

        // Salt <-> Sodium consistency (only when both are explicitly parsed)
        var saltSodiumMismatch = false
        if (salt != null && sodium != null && (salt > 0.05 || sodium > 20.0)) {
            val expectedSalt = sodium * 2.5 / 1000.0
            val diff = abs(salt - expectedSalt)
            if (diff <= maxOf(0.25, expectedSalt * 0.25)) {
                score += 2.0
            } else {
                saltSodiumMismatch = true
                score -= 5.0
            }
        }

        // Plausible value ranges
        var rangeViolations = 0
        for ((name, data) in n) {
            val bad = when (name) {
                "Energy" -> data.value < 0.0 || data.value > 950.0
                "Sodium" -> data.value < 0.0 || data.value > 40000.0
                else -> data.value < 0.0 || data.value > 100.0
            }
            if (bad) {
                rangeViolations++
                score -= 10.0
            }
        }

        // Confidence contribution
        val meanConfidence = n.values.map { it.confidence.toDouble() }.average()
        if (meanConfidence.isFinite()) {
            score += meanConfidence * 2.0
        }

        var missingScoreInputs = 0
        if (energy == null) missingScoreInputs++
        if (sugars == null) missingScoreInputs++
        if (sat == null) missingScoreInputs++
        if (sodium == null && salt == null) missingScoreInputs++

        return PlausibilityReport(
            score = score,
            hierarchyViolations = hierarchyViolations,
            massBalanceViolation = massBalanceViolation,
            energyMismatch = energyMismatch,
            saltSodiumMismatch = saltSodiumMismatch,
            rangeViolations = rangeViolations,
            missingScoreInputs = missingScoreInputs
        )
    }

    fun chooseBetter(a: ParsedLabel, b: ParsedLabel): ParsedLabel {
        val scoreA = evaluate(a)
        val scoreB = evaluate(b)
        return if (scoreB.score > scoreA.score) b else a
    }
}
