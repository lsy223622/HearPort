package com.hearport.android

internal data class CalibrationProgress(
    val goal: Int, val index: Int, val count: Int, val seconds: Int, val validating: Boolean,
    val receivedPackets: Int, val remainingSeconds: Int, val parameters: AdaptiveParameters?,
)

internal data class CalibrationRecommendation(
    val profile: Int, val parameters: AdaptiveParameters?, val measurement: CalibrationMeasurement?, val canApply: Boolean,
)

internal data class CalibrationResult(
    val planId: Int,
    val goal: Int,
    val maximum: Int,
    val complete: Boolean,
    val recommendations: List<CalibrationRecommendation>,
    val transportComparison: String? = null,
    val reportSections: String = "",
)

internal class CalibrationSession(val setup: CalibrationMessage, private val reserve: Int, preferredReliable: Boolean) {
    private data class LegacyPoint(
        val round: Int, val mask: Int, val parameters: AdaptiveParameters, val measurement: CalibrationMeasurement,
        val fingerprint: String,
    )

    private val adaptive = if (setup.goal != 0) AdaptiveCalibrationSearch(setup.goal, setup.budget.maximum, reserve, preferredReliable) else null
    private val legacyBudgets = if (adaptive == null) calibrationBudgets(setup.budget.maximum, reserve) else emptyList()
    private val samples = mutableListOf<Pair<CalibrationTrace, Long>>()
    private val validation = mutableListOf<LegacyPoint>()
    private var curve = emptyList<LegacyPoint>()
    private var legacySelected = emptyMap<Int, LegacyPoint>()
    private var legacyChoices = emptyList<CalibrationChoice>()
    private var legacyAnalyzed = false
    private val legacyFinishedRounds: Int get() = (if (legacyAnalyzed) 4 else samples.size) + validation.size
    private var pending: AdaptiveParameters? = null
    private var terminalSelection = false
    private var trace: CalibrationTrace? = null
    private var lastGeneration = 0

    init {
        require(setup.kind == CalibrationMessage.Kind.SETUP && reserve >= 0)
        require(if (adaptive == null) legacyBudgets.any { it.maximum == setup.budget.maximum }
            else setup.budget.maximum > reserve + 5)
    }

    fun begin(round: CalibrationMessage, now: Long): CalibrationMessage {
        require(round.kind == CalibrationMessage.Kind.ROUND && round.planId == setup.planId && round.goal == setup.goal &&
            round.outputReserve == reserve && round.budget.valid(reserve) && round.budget.maximum <= setup.budget.maximum &&
            round.generation != 0 && (lastGeneration == 0 || round.generation - lastGeneration > 0) &&
            round.firstSourceFrame == Integer.toUnsignedLong(round.firstSequence) * 120)
        if (adaptive != null) {
            val expected = requireNotNull(pending)
            require(trace == null && round.index == adaptive.observations.size + 1 && round.count == 16 &&
                round.phase == (if (adaptive.validating) 1 else 0))
            require(round.profileMask == setup.goal && round.parameters() == expected &&
                round.seconds == setup.seconds * (if (adaptive.validating) 2 else 1) &&
                round.firstSequence == (round.index - 1) * setup.seconds * 800)
            pending = null
        } else {
            val previous = trace?.round
            val expectedIndex = legacyFinishedRounds + (if (previous == null) 1 else 2)
            require(round.index == expectedIndex && round.seconds == setup.seconds &&
                round.firstSequence == (round.index - 1) * setup.seconds * 400)
            if (round.phase == 0) {
                val samplingBudget = legacyBudgets.first { it.maximum == setup.budget.maximum }
                val reliable = (round.index in 2..3) != (setup.planId and 1 != 0)
                require(!legacyAnalyzed && round.index <= 4 && round.count == 4 && round.budget == samplingBudget &&
                    round.reliable == reliable && round.profileMask == 0)
            } else {
                val choice = round.parameters().choice(round.profileMask)
                require(legacyAnalyzed && round.index > 4 && round.count == 4 + legacyChoices.size * 2 &&
                    choice in legacyChoices && validation.count { it.parameters.choice(it.mask) == choice } +
                    (if (previous?.parameters()?.choice(previous.profileMask) == choice) 1 else 0) < 2)
            }
            finishCurrent(now)
        }
        lastGeneration = round.generation
        trace = CalibrationTrace(round, now)
        return CalibrationMessage(CalibrationMessage.Kind.ACK, setup.planId, setup.goal, phase = round.phase, index = round.index)
    }

    fun analyze(now: Long, onProgress: (Int, Int) -> Unit = { _, _ -> }): CalibrationMessage {
        val selection = CalibrationMessage(CalibrationMessage.Kind.SELECTION, setup.planId, setup.goal)
        if (adaptive != null) {
            require(pending == null && !terminalSelection)
            finishCurrent(now)
            val next = adaptive.next()
            pending = next
            terminalSelection = next == null
            return if (next == null) selection else selection.copy(
                phase = if (adaptive.validating) 1 else 0, choices = listOf(next.choice(setup.goal)), format = next.format)
        }
        require(!legacyAnalyzed && samples.size + (if (trace == null) 0 else 1) == 4)
        finishCurrent(now)
        var done = 0
        val total = samples.size * legacyBudgets.size
        val points = samples.flatMap { (sample, endAt) ->
            val fingerprint = sample.fingerprint()
            legacyBudgets.map { budget ->
                val measurement = sample.evaluate(budget, endAt)
                onProgress(++done, total)
                LegacyPoint(sample.round.index, 0, sample.round.parameters().copy(budget = budget), measurement, fingerprint)
            }
        }
        curve = points.groupBy { it.parameters }.values.map { group ->
            group.first().copy(measurement = CalibrationMeasurement(
                group.size == 2 && group.all { it.measurement.valid }, group.maxOf { it.measurement.gapRatio },
                group.maxOf { it.measurement.longestGapMilliseconds }, group.mapNotNull { it.measurement.ageP95Milliseconds }.maxOrNull(),
                group.size,
            ), fingerprint = group.joinToString(",") { it.fingerprint })
        }
        val valid = curve.filter { it.measurement.valid }
        val byLatency = compareBy<LegacyPoint>({ it.measurement.ageP95Milliseconds }, { it.measurement.gapRatio },
            { it.measurement.longestGapMilliseconds }, { it.parameters.budget.maximum }, { it.parameters.budget.target }, { it.parameters.reliable })
        val byStability = compareBy<LegacyPoint>({ it.measurement.gapRatio }, { it.measurement.longestGapMilliseconds }).then(byLatency)
        legacySelected = listOf(1, 2, 4).mapNotNull { goal ->
            val best = if (goal == 4) valid.minWithOrNull(byStability)
                else valid.filter { AdaptiveCalibrationSearch.meets(it.measurement, goal) }.minWithOrNull(byLatency)
            best?.let { goal to it }
        }.toMap()
        legacyChoices = legacySelected.entries.groupBy { it.value.parameters }.map { (parameters, entries) ->
            parameters.choice(entries.fold(0) { mask, entry -> mask or entry.key })
        }
        samples.clear()
        legacyAnalyzed = true
        return selection.copy(choices = legacyChoices)
    }

    fun receive(packet: ByteArray, capturedAt: Long?, now: Long, uncertaintyNanos: Long = 0) {
        trace?.receive(packet, capturedAt, now, uncertaintyNanos)
    }

    fun feedback(now: Long): CalibrationFeedback? = trace?.feedback(now)

    fun progress(now: Long): CalibrationProgress {
        val active = trace
        val manifest = active?.round
        val adaptiveCount = adaptive?.observations?.size
        val seconds = manifest?.seconds ?: setup.seconds
        val elapsedSeconds = active?.let { (now - it.beganAt).coerceAtLeast(0) / 1_000_000_000L } ?: 0L
        return CalibrationProgress(setup.goal, manifest?.index ?: adaptiveCount ?: legacyFinishedRounds,
            manifest?.count ?: if (adaptive != null) 16 else 4 + legacyChoices.size * 2, seconds,
            manifest?.phase == 1 || adaptive?.validating == true, active?.received ?: 0,
            (seconds - elapsedSeconds).coerceAtLeast(0).toInt(), manifest?.parameters() ?: pending)
    }

    fun finish(now: Long, complete: Boolean): CalibrationResult {
        finishCurrent(now)
        val search = adaptive
        if (search != null) {
            val selected = search.selected
            val checks = search.observations.filter { it.validation && it.parameters == selected }.map { it.measurement }
            val observed = complete && terminalSelection && checks.size == 2 && checks.all(AdaptiveCalibrationSearch::validMeasurement)
            val recommendation = selected?.let {
                val worst = checks.maxWithOrNull(compareBy({ row -> row.gapRatio }, { row -> row.longestGapMilliseconds }))
                CalibrationRecommendation(setup.goal, it, worst,
                    observed && checks.all { row -> setup.goal == 4 || AdaptiveCalibrationSearch.meets(row, setup.goal) })
            }
            return CalibrationResult(setup.planId, setup.goal, setup.budget.maximum, observed, listOfNotNull(recommendation), search.transportComparison)
        }
        val observed = complete && legacyAnalyzed && legacyChoices.isNotEmpty() && validation.size == legacyChoices.size * 2 &&
            legacyChoices.all { choice -> validation.count { it.parameters.choice(it.mask) == choice && it.measurement.valid } == 2 }
        val recommendations = listOf(1, 2, 4).map { goal ->
            val selected = legacySelected[goal]
            val checks = validation.filter { it.parameters == selected?.parameters }.map { it.measurement }
            CalibrationRecommendation(goal, selected?.parameters, selected?.measurement,
                observed && selected != null && checks.all { goal == 4 || AdaptiveCalibrationSearch.meets(it, goal) })
        }
        return CalibrationResult(setup.planId, 0, setup.budget.maximum, observed, recommendations,
            reportSections = report(observed, recommendations))
    }

    private fun finishCurrent(now: Long) {
        val active = trace ?: return
        trace = null
        val round = active.round
        val parameters = round.parameters()
        if (adaptive != null) adaptive.record(parameters, active.evaluate(round.budget, now), round.phase == 1)
        else if (round.phase == 0) samples += active to now
        else validation += LegacyPoint(round.index, round.profileMask, parameters, active.evaluate(round.budget, now), active.fingerprint())
    }

    private fun CalibrationMessage.parameters() = AdaptiveParameters(reliable, format, budget, outputReserve)

    private fun report(complete: Boolean, recommendations: List<CalibrationRecommendation>): String = buildString {
        fun bool(value: Boolean) = if (value) 1 else 0
        appendLine("calibration_summary_v1")
        appendLine("version\tplan_id\tcomplete\tseconds\tceiling_ms\tprofile\treliable\ttarget_ms\tmaximum_ms\treserve_ms\tmet_goal\tstatus\tage_p95_ms\tgap_ratio\tlongest_gap_ms")
        for (row in recommendations) {
            val p = row.parameters
            val m = row.measurement
            val status = when {
                p == null -> "unavailable"
                !complete -> "incomplete"
                !row.canApply -> "not_met"
                validation.any { it.parameters == p && m != null && (it.measurement.gapRatio > m.gapRatio ||
                    it.measurement.longestGapMilliseconds > m.longestGapMilliseconds) } -> "provisional"
                else -> "observed"
            }
            appendLine(listOf(1, Integer.toUnsignedString(setup.planId), bool(complete), setup.seconds, setup.budget.maximum,
                row.profile, bool(p?.reliable == true), p?.budget?.target ?: 0, p?.budget?.maximum ?: 0, p?.reserve ?: 0,
                bool(p != null), status, m?.ageP95Milliseconds ?: "-", m?.gapRatio ?: "-", m?.longestGapMilliseconds ?: "-").joinToString("\t"))
        }
        for ((name, rows) in listOf("calibration_curve_v1" to curve, "calibration_validation_v1" to validation)) {
            appendLine()
            appendLine(name)
            appendLine("round\treliable\ttarget_ms\tmaximum_ms\treserve_ms\tvalid\tsample_count\tage_p95_ms\tgap_ratio\tlongest_gap_ms\tsource_gap_ratio\toutput_gap_ratio\tstartup_ms\tinput_hash")
            for ((round, _, p, m, fingerprint) in rows) {
                appendLine(listOf(round, bool(p.reliable), p.budget.target, p.budget.maximum, p.reserve, bool(m.valid), m.sampleCount,
                    m.ageP95Milliseconds ?: "-", m.gapRatio, m.longestGapMilliseconds, m.gapRatio, m.gapRatio,
                    p.budget.target - p.reserve, fingerprint).joinToString("\t"))
            }
        }
    }
}
