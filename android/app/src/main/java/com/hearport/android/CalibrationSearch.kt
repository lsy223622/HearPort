package com.hearport.android

internal data class AdaptiveParameters(
    val reliable: Boolean, val format: CalibrationFormat, val budget: CalibrationBudget, val reserve: Int,
) {
    fun choice(profile: Int) = CalibrationChoice(profile, reliable, budget, reserve)
}

internal data class CalibrationMeasurement(
    val valid: Boolean,
    val gapRatio: Double,
    val longestGapMilliseconds: Double,
    val ageP95Milliseconds: Double?,
    val sampleCount: Int,
)

internal data class AdaptiveObservation(
    val parameters: AdaptiveParameters, val measurement: CalibrationMeasurement, val validation: Boolean,
)

internal class AdaptiveCalibrationSearch(
    private val goal: Int,
    private val maximum: Int,
    private val reserve: Int,
    private val preferredReliable: Boolean,
) {
    private val rows = mutableListOf<AdaptiveObservation>()
    val observations: List<AdaptiveObservation> get() = rows
    var selected: AdaptiveParameters? = null
        private set
    val validating: Boolean get() = selected != null

    private fun parameters(reliable: Boolean, format: CalibrationFormat, requestedCap: Int): AdaptiveParameters {
        val cap = minOf(maximum, maxOf(reserve + 20, requestedCap))
        val target = minOf(cap - 5, maxOf(reserve + 5, cap * (if (goal == 1) 5 else 7) / 50 * 5))
        return AdaptiveParameters(reliable, format, CalibrationBudget(target, cap), reserve)
    }

    fun record(p: AdaptiveParameters, measurement: CalibrationMeasurement, validation: Boolean) {
        rows += AdaptiveObservation(p, measurement, validation)
    }

    private fun samples(p: AdaptiveParameters) = rows.filter { !it.validation && it.parameters == p }.map { it.measurement }
    private fun qualifies(p: AdaptiveParameters) = samples(p).let { it.size >= 2 && it.all { row -> meets(row, goal) } }
    private fun worstGap(p: AdaptiveParameters) = samples(p).maxOf { it.gapRatio }

    private fun shortlist(candidates: List<AdaptiveParameters>): List<AdaptiveParameters> {
        var pool = candidates.distinct().filter { p -> samples(p).let { it.size >= 2 && it.all(::validMeasurement) } }
        val qualified = pool.filter(::qualifies)
        if (qualified.isNotEmpty()) pool = qualified
        // Retain candidates within the repeat variation observed for both settings.
        fun retainNearBest(metric: (CalibrationMeasurement) -> Double, floor: Double) {
            val ranges = pool.associateWith { p -> samples(p).map(metric).let { it.max() to it.max() - it.min() } }
            val reference = ranges.values.minWithOrNull(compareBy({ it.first }, { it.second })) ?: return
            pool = pool.filter { p ->
                val (worst, spread) = ranges.getValue(p)
                worst - reference.first <= maxOf(floor, reference.second + spread)
            }
        }
        if (qualified.isNotEmpty() && goal != 4) retainNearBest({ requireNotNull(it.ageP95Milliseconds) }, 5.0)
        retainNearBest({ it.gapRatio }, 0.0001)
        retainNearBest({ it.longestGapMilliseconds }, 5.0)
        retainNearBest({ requireNotNull(it.ageP95Milliseconds) }, 5.0)
        return pool
    }

    private fun best(candidates: List<AdaptiveParameters>): AdaptiveParameters? = shortlist(candidates).let { pool ->
        pool.firstOrNull { it.reliable == preferredReliable } ?: pool.firstOrNull()
    }

    val transportComparison: String get() {
        val choice = selected ?: return "insufficient"
        val peer = choice.copy(reliable = !choice.reliable)
        if (samples(peer).let { it.size < 2 || !it.all(::validMeasurement) }) return "insufficient"
        return if (shortlist(listOf(choice, peer)).size == 2) "similar" else "measured"
    }

    fun next(): AdaptiveParameters? {
        selected?.let { return if (rows.count { row -> row.validation } < 2) it else null }
        val explored = rows.filter { !it.validation }
        if (explored.size < 4) {
            val initialCap = when (goal) { 1 -> 80; 2 -> 150; else -> maximum }
            return parameters(explored.size in 1..2, CalibrationFormat.DEFAULT_OPUS, initialCap)
                .takeIf { it.budget.valid(reserve) }
        }
        val offset = explored.size % 4
        if (offset != 0) {
            val first = explored[explored.size - offset].parameters
            return first.copy(reliable = if (offset in 1..2) !first.reliable else first.reliable)
        }
        val tried = explored.map { it.parameters }
        val best = best(tried) ?: return null
        val recent = best(tried.takeLast(4)) ?: return null
        val passing = qualifies(best)
        val next = if (passing) {
            val shorter = best.copy(format = CalibrationFormat(true, 256_000, 120))
            val pcm = best.copy(format = CalibrationFormat.PCM)
            when {
                shorter !in tried -> shorter
                worstGap(best) == 0.0 && pcm !in tried -> pcm
                else -> {
                    val failed = explored.filter { row ->
                        val p = row.parameters
                        !meets(row.measurement, goal) && p.reliable == best.reliable &&
                            p.format == best.format && p.budget.maximum < best.budget.maximum
                    }.maxOfOrNull { it.parameters.budget.maximum } ?: (reserve + 20)
                    val cap = best.budget.maximum - maxOf(5, (best.budget.maximum - failed) / 10 * 5)
                    parameters(best.reliable, best.format, cap)
                }
            }
        } else {
            val severeGaps = worstGap(recent) / gapLimit(goal) > 4
            if (recent.format.opus && (recent.format.bitrate != 192_000 || recent.format.frameCount != 480)) {
                val frames = if (severeGaps) 480 else minOf(480, recent.format.frameCount * 2)
                recent.copy(format = CalibrationFormat(true, 192_000, frames))
            } else {
                val step = if (severeGaps) maxOf(20, (maximum - recent.budget.maximum) / 2) else 10
                parameters(recent.reliable, recent.format, recent.budget.maximum + step)
            }
        }
        if (explored.size >= 12 || next in tried) {
            selected = best
            return best
        }
        return next
    }

    companion object {
        private fun gapLimit(goal: Int): Double = when (goal) { 1 -> 0.005; 2 -> 0.001; else -> 0.0001 }

        fun validMeasurement(m: CalibrationMeasurement): Boolean = m.valid &&
            m.ageP95Milliseconds?.let { it.isFinite() && it >= 0 } == true &&
            m.gapRatio in 0.0..1.0 && m.longestGapMilliseconds.isFinite() && m.longestGapMilliseconds >= 0

        fun meets(m: CalibrationMeasurement, goal: Int): Boolean = validMeasurement(m) &&
            m.gapRatio <= gapLimit(goal) && m.longestGapMilliseconds <= when (goal) { 1 -> 40.0; 2 -> 20.0; else -> 10.0 }
    }
}
