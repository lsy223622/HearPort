package com.hearport.android

import java.io.Closeable

internal enum class AudioEncoding(val bitrate: Int) { Pcm(0), Opus192(192_000), Opus256(256_000) }

internal class OpusPlayout(
    private val profile: PlaybackProfile,
    private val samples: (AudioBlock) -> Unit,
    firstSequence: Int = 0,
    private val sequenceEnd: Int? = null,
    private val onDecode: ((Long, Int, Boolean) -> Unit)? = null,
) : Closeable {
    private data class Packet(val data: ByteArray, val capture: Long)
    private val step = profile.opusFrames / AUDIO_FRAMES
    private val capacity = profile.maximumMs * 48 / profile.opusFrames + 8
    private val queued = mutableMapOf<Int, Packet>()
    private var next = firstSequence
    private var decoder = NativeQuic.openOpus()
    private val loss = ByteArray(0)

    fun accept(data: ByteArray, capture: Long) {
        if (data.size !in 33..1024 || data.u16(12) != profile.opusFrames || data.u16(14) != 5) return
        val sequence = data.i32(8)
        val source = data.i64(24).toULong()
        if (source % 120uL != 0uL || (source / 120uL).toInt() != sequence ||
            Integer.remainderUnsigned(sequence, step) != 0 || sequence - next < 0) return
        if (sequence - next > capacity * step) {
            close()
            decoder = NativeQuic.openOpus()
            next = sequence
        }
        if (queued.size < capacity) queued.putIfAbsent(sequence, Packet(data, capture))
    }

    fun advance(now: Long) {
        repeat(32) {
            val sequence = next
            if (sequence == sequenceEnd) return
            val packet = queued.remove(sequence)
            if (packet == null) {
                val future = queued.minByOrNull { it.key - sequence } ?: return
                val missingCapture = future.value.capture - (future.key - sequence) * 2_500_000L
                if (now < missingCapture + (profile.targetMs - profile.outputReserveMs - 2).coerceAtLeast(0) * 1_000_000L) return
                conceal(sequence, deadline(missingCapture), now)
            } else {
                val deadline = deadline(packet.capture)
                if (now < deadline) {
                    val started = if (onDecode != null) System.nanoTime() else 0L
                    val decoded = NativeQuic.decodeOpus(decoder, packet.data.copyOfRange(32, packet.data.size), profile.opusFrames)
                    onDecode?.invoke(System.nanoTime() - started, 0, decoded != null)
                    if (decoded != null) {
                        emit(decoded, sequence, deadline)
                    } else {
                        conceal(sequence, deadline, now)
                    }
                } else {
                    conceal(sequence, deadline, now)
                }
            }
            next += step
        }
    }

    private fun deadline(capture: Long) = capture + (profile.maximumMs - profile.outputReserveMs) * 1_000_000L

    private fun emit(decoded: FloatArray, sequence: Int, deadline: Long) {
        repeat(step) { i ->
            val start = i * AUDIO_FRAMES * 2
            val stereo = decoded.copyOfRange(start, start + AUDIO_FRAMES * 2)
            samples(AudioBlock(sequence + i, stereo, deadline + i * 2_500_000L))
        }
    }

    private fun conceal(sequence: Int, deadline: Long, now: Long) {
        val decoded = NativeQuic.decodeOpus(decoder, loss, profile.opusFrames)
        onDecode?.invoke(0, profile.opusFrames, false)
        if (now < deadline && decoded != null) emit(decoded, sequence, deadline)
    }

    override fun close() {
        if (decoder != 0L) NativeQuic.freeOpus(decoder)
        decoder = 0L
        queued.clear()
    }
}
