package org.isabet.core

import java.math.BigDecimal
import java.math.RoundingMode

// Numerics that must match the Python side bit for bit (scenario outputs).

/** Not null and finite (Python `_finite`). */
internal fun finite(x: Double?): Boolean = x != null && x.isFinite()

/** Not null, finite and > 0 (Python `_positive`). */
internal fun positive(x: Double?): Boolean = x != null && x.isFinite() && x > 0

/** Python round(x, digits): the exact binary value rounded half to even. */
internal fun pyRound(x: Double, digits: Int = 0): Double =
    BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN).toDouble()

/** Python statistics.median: the middle value, or the mean of the two middle ones. */
internal fun median(values: List<Double>): Double {
    require(values.isNotEmpty()) { "median of no values" }
    val x = values.sorted()
    val n = x.size
    return if (n % 2 == 1) x[n / 2] else (x[n / 2 - 1] + x[n / 2]) / 2
}

internal fun medianOrNull(values: List<Double>): Double? = if (values.isEmpty()) null else median(values)

/**
 * 90th percentile with linear interpolation between order statistics (numpy's
 * default, contracts README "Squint baseline"): x[k] + f (x[k+1] - x[k]) with
 * k + f = 0.9 (n - 1). Null for no values.
 */
fun p90OrNull(values: List<Double>): Double? {
    if (values.isEmpty()) return null
    val x = values.sorted()
    val pos = 0.9 * (x.size - 1)
    val k = pos.toInt()
    val f = pos - k
    return if (k + 1 >= x.size) x[k] else x[k] + f * (x[k + 1] - x[k])
}
