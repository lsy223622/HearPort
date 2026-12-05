package com.hearport.android

import java.nio.ByteBuffer

internal fun ByteArray.u16(offset: Int): Int =
    ((this[offset].toInt() and 255) shl 8) or (this[offset + 1].toInt() and 255)

internal fun ByteArray.i32(offset: Int): Int = ByteBuffer.wrap(this, offset, 4).int
internal fun ByteArray.i64(offset: Int): Long = ByteBuffer.wrap(this, offset, 8).long

internal class ClockMapping {
    private data class Sample(val offset: Long, val delay: Long, val at: Long)
    private val samples = ArrayDeque<Sample>()

    fun clear() = samples.clear()

    fun observe(sent: Long, remoteReceived: Long, remoteSent: Long, now: Long): Boolean {
        if (sent <= 0 || remoteReceived <= 0 || remoteSent < remoteReceived || now < sent) return false
        val roundTrip = now - sent
        val work = remoteSent - remoteReceived
        if (work > roundTrip || roundTrip > 5_000_000_000L) return false
        val localMid = sent + roundTrip / 2
        val remoteMid = remoteReceived + work / 2
        while (samples.isNotEmpty() && now - samples.first().at > 10_000_000_000L) samples.removeFirst()
        samples.addLast(Sample(localMid - remoteMid, roundTrip - work, now))
        if (samples.size > 12) samples.removeFirst()
        return true
    }

    fun toLocal(remote: Long): Long? = samples.minByOrNull { it.delay }?.let { remote + it.offset }
    fun toRemote(local: Long): Long? = samples.minByOrNull { it.delay }?.let { local - it.offset }
    fun uncertainty(): Long? = samples.minOfOrNull { it.delay / 2 }
}

internal fun timedPcmLength(data: ByteArray, offset: Int): Int? {
    if (data.size - offset < 32) return null
    return when (data.u16(offset + 14)) {
        0, 2 -> 992
        7 -> {
            if (data.size - offset < 35) return null
            val rate = data.u16(offset + 32)
            val bits = data[offset + 34].toInt() and 255
            val source = data.i64(offset + 24).toULong()
            require(rate in 8000..48000 && bits in 8..32)
            val block = ((source / 120uL) % 400uL).toInt()
            val frames = (block + 1) * rate / 400 - block * rate / 400
            35 + frames * 2 * ((bits + 7) / 8)
        }
        else -> throw IllegalArgumentException("Unsupported timed PCM record")
    }
}

internal fun timedPcm(data: ByteArray, expiresAt: Long): AudioBlock {
    require(data.size == timedPcmLength(data, 0) && data.u16(12) == AUDIO_FRAMES)
    val sequence = data.i32(8)
    if (data.u16(14) != 7) return pcmBlock(data, 32, sequence, expiresAt)
    val bits = data[34].toInt() and 255
    val width = (bits + 7) / 8
    val frames = (data.size - 35) / (2 * width)
    val downsampled = FloatArray(frames * 2) { i ->
        var value = 0
        repeat(width) { byte -> value = value or ((data[35 + i * width + byte].toInt() and 255) shl (8 * byte)) }
        val sample = if (bits == 32) Float.fromBits(value) else {
            val shift = 32 - bits
            ((value shl shift) shr shift).toFloat() / (1 shl (bits - 1))
        }
        if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
    }
    val converted = FloatArray(AUDIO_FRAMES * 2) { i ->
        val position = (i / 2) * (frames - 1f) / (AUDIO_FRAMES - 1)
        val whole = position.toInt()
        val channel = i % 2
        val a = downsampled[whole * 2 + channel]
        val b = downsampled[(whole + 1).coerceAtMost(frames - 1) * 2 + channel]
        a + (b - a) * (position - whole)
    }
    return AudioBlock(sequence, converted, expiresAt)
}

internal class ReliableRecords(private val coordinated: Boolean, private val opus: Boolean) {
    private var pending = ByteArray(0)
    var streamId = 0
        private set
    var generation = 0
        private set

    fun append(bytes: ByteArray, consume: (ByteArray) -> Unit) {
        pending += bytes
        var offset = 0
        if (generation == 0) {
            if (pending.size < 8) return
            streamId = pending.i32(0)
            generation = pending.i32(4)
            require(streamId != 0 && generation != 0)
            offset = 8
        }
        while (offset < pending.size) {
            val length = if (opus) {
                if (pending.size - offset < 2) break
                pending.u16(offset).also { require(it in 33..1024) }
            } else if (coordinated) timedPcmLength(pending, offset) ?: break else AUDIO_BYTES
            val prefix = if (opus) 2 else 0
            if (pending.size - offset < length + prefix) break
            val packet = pending.copyOfRange(offset + prefix, offset + prefix + length)
            require(packet.i32(0) == streamId)
            if (coordinated) require(packet.i32(4) == generation && (if (opus) packet.u16(14) == 5 else packet.u16(14) == 0 || packet.u16(14) == 7))
            consume(packet)
            offset += length + prefix
        }
        pending = pending.copyOfRange(offset, pending.size)
    }

    fun finish() { require(generation != 0 && pending.isEmpty()) }
}
