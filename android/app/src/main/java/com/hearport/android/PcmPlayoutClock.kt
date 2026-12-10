package com.hearport.android

internal class PcmPlayoutClock(targetMs: Int, maximumMs: Int) {
    private val targetHeadroomNs = (maximumMs - targetMs) * 1_000_000L
    private var nextAt: Long? = null

    fun advance(now: Long, expiresAt: Long = Long.MAX_VALUE) {
        val scheduled = nextAt ?: now
        val captureTarget = if (expiresAt == Long.MAX_VALUE) scheduled else expiresAt - targetHeadroomNs
        nextAt = maxOf(scheduled, captureTarget) + 2_500_000L
    }

    fun missingWait(now: Long): Long = nextAt?.let { (it - now).coerceAtLeast(0L) } ?: 0L

    fun reset() { nextAt = null }
}

internal fun pcmGap(previous: FloatArray): FloatArray = FloatArray(AUDIO_FRAMES * 2) { index ->
    val gain = 1f - (index / 2).toFloat() / (AUDIO_FRAMES - 1)
    previous[previous.size - 2 + index % 2] * gain
}

internal fun fadeInPcm(samples: FloatArray): FloatArray = FloatArray(samples.size) { index ->
    samples[index] * ((index / 2).toFloat() / (samples.size / 2 - 1))
}
