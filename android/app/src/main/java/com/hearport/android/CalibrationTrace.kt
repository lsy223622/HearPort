package com.hearport.android

import java.nio.ByteBuffer
import java.security.MessageDigest

internal data class CalibrationFeedback(
    val sequence: Int, val playedSourceFrame: Long, val bufferedMs: Int, val generation: Int, val reliable: Boolean,
)

internal class CalibrationTrace(val round: CalibrationMessage, val beganAt: Long) {
    private val slices = round.seconds * 400
    private val capture = LongArray(slices)
    private val arrival = LongArray(slices)
    private val uncertainty = LongArray(slices)
    private var captureStart: Long? = null
    private var latestSequence: Int? = null
    private var clockValid = true
    private var generation = round.generation
    var received = 0
        private set

    fun receive(packet: ByteArray, capturedAt: Long?, now: Long, uncertaintyNanos: Long) {
        val frameCount = round.format.frameCount
        val payload = if (round.format.opus) round.format.bitrate * frameCount / 384_000 else 960
        if (packet.size != 32 + payload) return
        val input = ByteBuffer.wrap(packet)
        val streamId = input.int
        val packetGeneration = input.int
        val sequence = input.int
        val frames = input.short.toInt()
        val kind = input.short.toInt()
        val remoteCapturedAt = input.long
        val sourceFrame = input.long
        val units = frameCount / 120
        val offset = Integer.toUnsignedLong(sequence) - Integer.toUnsignedLong(round.firstSequence)
        if (streamId != round.planId || packetGeneration == 0 || packetGeneration - generation < 0 || frames != frameCount ||
            (kind != 4 && (round.goal != 0 || kind != 2)) || remoteCapturedAt <= 0 ||
            offset < 0 || offset + units > slices || offset % units != 0L ||
            sourceFrame != round.firstSourceFrame + offset * 120) return
        if (capturedAt == null || capturedAt <= 0 || uncertaintyNanos < 0 || capturedAt - now > uncertaintyNanos) {
            clockValid = false
            return
        }
        if (generation != packetGeneration) {
            generation = packetGeneration
            latestSequence = null
        }
        val latest = latestSequence
        if (latest == null || Integer.compareUnsigned(sequence, latest) > 0) latestSequence = sequence
        if (captureStart == null) captureStart = capturedAt - offset * SLICE_NS
        received++
        val preparedAt = now + if (round.format.opus) 2_000_000 else 0
        for (unit in 0 until units) {
            val index = offset.toInt() + unit
            if (arrival[index] != 0L && arrival[index] <= preparedAt) continue
            arrival[index] = preparedAt
            capture[index] = capturedAt + unit * SLICE_NS
            uncertainty[index] = uncertaintyNanos
        }
    }

    fun evaluate(budget: CalibrationBudget, endAt: Long): CalibrationMeasurement {
        val start = captureStart ?: return CalibrationMeasurement(false, 1.0, 0.0, null, 1)
        val observable = ((endAt - start - round.budget.maximum * 1_000_000L) / SLICE_NS).coerceIn(0, slices.toLong()).toInt()
        if (observable == 0) return CalibrationMeasurement(false, 1.0, 0.0, null, 1)
        val ages = DoubleArray(observable)
        var played = 0
        var run = 0
        var longest = 0
        // Replay the same arrivals at each target cadence, with the negotiated preparation deadline.
        val target = start + (budget.target - round.outputReserve) * 1_000_000L
        for (i in 0 until observable) {
            val playout = target + i * SLICE_NS
            val deadline = capture[i] + (budget.maximum - round.outputReserve) * 1_000_000L - uncertainty[i]
            if (arrival[i] != 0L && arrival[i] <= playout && playout < deadline) {
                val age = (playout - capture[i] + uncertainty[i]).coerceAtLeast(0) / 1_000_000.0 + round.outputReserve
                ages[played++] = age
                run = 0
            } else {
                run++
                longest = maxOf(longest, run)
            }
        }
        ages.sort(0, played)
        val p95 = if (played != 0) ages[((played - 1) * 0.95).toInt()] else null
        return CalibrationMeasurement(clockValid && observable == slices && p95 != null,
            (observable - played).toDouble() / observable, longest * 2.5, p95, 1)
    }

    fun feedback(now: Long): CalibrationFeedback? {
        val sequence = latestSequence ?: return null
        val start = captureStart ?: return null
        val target = start + (round.budget.target - round.outputReserve) * 1_000_000L
        val played = ((now - target) / SLICE_NS).coerceIn(0, slices.toLong()).toInt()
        var end = played
        while (end < slices && arrival[end] in 1..now) end++
        return CalibrationFeedback(sequence, round.firstSourceFrame + played * 120L,
            (end - played) * 5 / 2, generation, round.reliable)
    }

    fun fingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteBuffer.allocate(24)
        for (i in 0 until slices) {
            bytes.clear()
            bytes.putLong(capture[i]).putLong(arrival[i]).putLong(uncertainty[i])
            digest.update(bytes.array())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object { private const val SLICE_NS = 2_500_000L }
}
