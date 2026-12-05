package com.hearport.android

internal enum class LinkStability { Unknown, Poor, Variable, Stable }

internal data class LinkStatus(val stability: LinkStability, val latestMs: Double?, val spreadMs: Double?, val samples: Int)

internal class LinkTiming {
    private data class Sample(val time: Long, val rttMs: Double)
    private val samples = ArrayDeque<Sample>()
    private var stability = LinkStability.Unknown
    private var improvement: Pair<LinkStability, Long>? = null
    private var startedAt: Long? = null

    fun record(now: Long, rtt: Long) {
        if (rtt !in 0..500_000_000 || samples.lastOrNull()?.let { now <= it.time } == true) return
        samples.addLast(Sample(now, rtt / 1_000_000.0))
        prune(now)
    }

    fun status(now: Long): LinkStatus {
        val started = startedAt ?: now.also { startedAt = it }
        prune(now)
        val latest = samples.lastOrNull()
        if (now - (latest?.time ?: started) > 6_000_000_000L) {
            stability = LinkStability.Poor
            improvement = null
            return LinkStatus(stability, null, null, samples.size)
        }
        if (latest == null || samples.size < 3 || latest.time - samples.first().time < 4_000_000_000L) {
            return LinkStatus(stability, latest?.rttMs, null, samples.size)
        }
        val sorted = samples.map { it.rttMs }.sorted()
        val spread = percentile(sorted, .9) - percentile(sorted, .1)
        val candidate = when {
            spread <= 10 -> LinkStability.Stable
            spread <= 30 -> LinkStability.Variable
            else -> LinkStability.Poor
        }
        if (stability == LinkStability.Unknown || candidate <= stability) {
            stability = candidate
            improvement = null
        } else if (improvement?.first != candidate) {
            improvement = candidate to now
        } else if (now - requireNotNull(improvement).second >= 8_000_000_000L) {
            stability = candidate
            improvement = null
        }
        return LinkStatus(stability, latest.rttMs, spread, samples.size)
    }

    private fun prune(now: Long) {
        while (samples.firstOrNull()?.let { now - it.time > 12_000_000_000L } == true) samples.removeFirst()
    }

    private fun percentile(sorted: List<Double>, fraction: Double): Double {
        val position = (sorted.size - 1) * fraction
        val lower = position.toInt()
        val upper = (lower + 1).coerceAtMost(sorted.lastIndex)
        return sorted[lower] + (sorted[upper] - sorted[lower]) * (position - lower)
    }
}
